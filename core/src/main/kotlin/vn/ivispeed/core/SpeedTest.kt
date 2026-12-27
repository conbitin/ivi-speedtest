package vn.ivispeed.core

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.random.Random

enum class Phase { LATENCY, DOWNLOAD, UPLOAD }

/** Fixed on purpose: results from two devices compare only if both ran the same test. */
data class TestProfile(
    val connections: Int = 6,
    val durationMs: Long = 10_000,
    val warmupMs: Long = 2_000,
    val pings: Int = 20,
    val chunkBytes: Int = 25_000_000,
)

/** The server refuses more tests for now. [retryAfterSeconds] is null when it did not say for how long. */
class RateLimitedException(val retryAfterSeconds: Long?) : IOException("HTTP 429")

data class RunResult(val measurement: Measurement, val server: String, val bytesUsed: Long)

interface SpeedRunner {
    /** Blocks for the whole test. Throws [IOException] on failure, [CancellationException] on [cancel]. */
    fun run(): RunResult
    fun cancel()
}

/**
 * Measures against any server offering `GET /__down?bytes=N` and `POST /__up`
 * (Cloudflare's speed test, or tools/server.py on your own machine).
 *
 * Speed is bytes moved after the warm-up divided by the time that took, summed over parallel
 * connections. The warm-up is left out because TCP is still ramping up during it.
 */
class SpeedTest(
    baseUrl: String,
    private val profile: TestProfile = TestProfile(),
    private val onProgress: (phase: Phase, fraction: Float, value: Double) -> Unit = { _, _, _ -> },
) : SpeedRunner {
    private val base = baseUrl.trimEnd('/')
    private val open: MutableSet<HttpURLConnection> =
        Collections.newSetFromMap(ConcurrentHashMap<HttpURLConnection, Boolean>())
    private val bytesUsed = AtomicLong()
    @Volatile private var cancelled = false

    override fun cancel() { cancelled = true }

    override fun run(): RunResult {
        val server = serverName()
        val pings = idleLatency()
        val jitter = pings.zipWithNext { a, b -> abs(a - b) }.average().takeIf { !it.isNaN() } ?: 0.0
        val (down, loadedDown) = throughput(Phase.DOWNLOAD, ::downloadChunk)
        val (up, loadedUp) = throughput(Phase.UPLOAD, ::uploadChunk)
        return RunResult(
            Measurement(down, up, median(pings), jitter, loadedDown, loadedUp), server, bytesUsed.get(),
        )
    }

    private fun checkCancelled() { if (cancelled) throw CancellationException("cancelled") }

    private fun connect(path: String): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 10_000
            useCaches = false
            // Otherwise Android asks for gzip and we would count decompressed bytes.
            setRequestProperty("Accept-Encoding", "identity")
        }

    private fun HttpURLConnection.requireOk() {
        val code = responseCode
        if (code == 200) return
        val retryAfter = getHeaderField("Retry-After")?.trim()?.toLongOrNull()
        disconnect()
        throw if (code == 429) RateLimitedException(retryAfter) else IOException("HTTP $code")
    }

    /** Host, plus Cloudflare's data centre when there is one: two devices can land on different ones. */
    private fun serverName(): String {
        val host = URL(base).host
        if (!host.endsWith("cloudflare.com")) return host
        return try {
            val trace = connect("/cdn-cgi/trace").inputStream.use { it.readBytes().decodeToString() }
            val colo = trace.lineSequence().firstOrNull { it.startsWith("colo=") }?.substringAfter('=')
            if (colo.isNullOrBlank()) host else "Cloudflare $colo"
        } catch (e: IOException) {
            host
        }
    }

    private fun ping(): Double {
        val c = connect("/__down?bytes=0")
        val start = System.nanoTime()
        c.responseCode
        val ms = (System.nanoTime() - start) / 1e6
        c.requireOk()
        c.inputStream.use(::drain) // Read to the end, so the connection is kept for the next ping.
        return ms
    }

    private fun drain(input: InputStream) {
        val buf = ByteArray(1024)
        while (input.read(buf) >= 0) Unit
    }

    private fun idleLatency(): List<Double> {
        ping() // Pays for DNS, TCP and TLS set-up.
        val out = ArrayList<Double>()
        repeat(profile.pings) { i ->
            checkCancelled()
            out += ping()
            onProgress(Phase.LATENCY, (i + 1f) / profile.pings, median(out))
            Thread.sleep(50)
        }
        return out
    }

    private class Load(val moved: AtomicLong = AtomicLong(), @Volatile var stop: Boolean = false)

    /** Returns speed in Mbps and median latency while loaded, in ms. */
    private fun throughput(phase: Phase, transfer: (Load) -> Unit): Pair<Double, Double> {
        checkCancelled()
        val load = Load()
        val loadedPings = Collections.synchronizedList(ArrayList<Double>())
        var lastError: IOException? = null
        // Being limited halfway would otherwise pass for a slow network.
        var limited: RateLimitedException? = null
        val start = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - start) / 1_000_000

        val threads = (1..profile.connections).map {
            worker {
                while (!load.stop) {
                    try {
                        transfer(load)
                    } catch (e: RateLimitedException) {
                        limited = e
                        return@worker
                    } catch (e: IOException) {
                        if (!load.stop) { lastError = e; pause(300) }
                    }
                }
            }
        } + worker {
            pause(profile.warmupMs)
            while (!load.stop) {
                try {
                    val ms = ping()
                    if (!load.stop) loadedPings += ms
                } catch (_: IOException) {
                    // One lost probe does not spoil the test.
                }
                pause(400)
            }
        }

        var warmBytes = 0L
        var warmAt = -1L
        val recent = ArrayDeque<Pair<Long, Long>>()
        val endBytes: Long
        val endAt: Long
        try {
            while (true) {
                Thread.sleep(100)
                checkCancelled()
                limited?.let { throw it }
                val now = System.nanoTime()
                val bytes = load.moved.get()
                val t = elapsedMs()
                if (bytes == 0L && t > 6_000) throw lastError ?: IOException("Máy chủ không phản hồi")
                if (warmAt < 0 && t >= profile.warmupMs) { warmAt = now; warmBytes = bytes }
                recent.addLast(now to bytes)
                if (recent.size > 11) recent.removeFirst()
                onProgress(
                    phase, (t.toFloat() / profile.durationMs).coerceAtMost(1f),
                    mbps(bytes - recent.first().second, now - recent.first().first),
                )
                if (t >= profile.durationMs) { endBytes = bytes; endAt = now; break }
            }
        } finally {
            load.stop = true
            open.forEach { it.disconnect() }
            threads.forEach { it.interrupt() }
            threads.forEach { it.join(2_000) }
            open.clear()
            bytesUsed.addAndGet(load.moved.get())
        }
        if (endBytes == warmBytes) throw lastError ?: IOException("Mất kết nối khi đang đo")
        return mbps(endBytes - warmBytes, endAt - warmAt) to median(loadedPings.toList())
    }

    private fun worker(body: () -> Unit) = Thread {
        try {
            body()
        } catch (_: InterruptedException) {
            // Test over.
        } catch (_: RuntimeException) {
            // Closing a connection from another thread can surface as an unchecked exception.
        }
    }.apply { isDaemon = true; start() }

    private fun pause(ms: Long) = Thread.sleep(ms)

    private inline fun HttpURLConnection.tracked(load: Load, body: HttpURLConnection.() -> Unit) {
        open += this
        try {
            if (!load.stop) body()
        } catch (e: IOException) {
            disconnect()
            throw e
        } finally {
            open -= this
        }
    }

    private fun downloadChunk(load: Load) = connect("/__down?bytes=${profile.chunkBytes}").tracked(load) {
        requireOk()
        val buf = ByteArray(64 * 1024)
        inputStream.use { input ->
            while (!load.stop) {
                val n = input.read(buf)
                if (n < 0) break
                load.moved.addAndGet(n.toLong())
            }
            if (load.stop) disconnect() // Else close() would read the rest of the chunk.
        }
    }

    private fun uploadChunk(load: Load) = connect("/__up").tracked(load) {
        requestMethod = "POST"
        doOutput = true
        setFixedLengthStreamingMode(profile.chunkBytes)
        setRequestProperty("Content-Type", "application/octet-stream")
        val out = outputStream
        var left = profile.chunkBytes
        while (left > 0 && !load.stop) {
            val n = minOf(left, payload.size)
            out.write(payload, 0, n)
            load.moved.addAndGet(n.toLong())
            left -= n
        }
        if (load.stop) { disconnect(); return@tracked }
        out.close()
        requireOk()
        inputStream.use(::drain)
    }

    private companion object {
        /** Random, so nothing on the path can compress it. */
        val payload: ByteArray = Random(1).nextBytes(16 * 1024)
    }
}
