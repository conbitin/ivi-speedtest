package vn.ivispeed.core

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.random.Random

/**
 * Measures against M-Lab with ndt7: one TCP connection for up to 10 s each way.
 * https://github.com/m-lab/ndt-server/blob/main/spec/ndt7-protocol.md
 *
 * M-Lab publishes every result with the public IP address, so ask the user before calling [run].
 *
 * - Download: bytes received here. Upload: bytes the server says it received, which leaves out
 *   whatever still sits in this device's send buffer. Both skip the first 2 s.
 * - Ping and jitter: WebSocket pings on the upload connection before it carries any data.
 * - Loaded latency: the server's own TCP round-trip time while data flows.
 *
 * @param site an M-Lab site such as "sin02", or null for one near the user.
 */
class Ndt7Test(
    private val site: String? = null,
    private val locateUrl: String = "https://locate.measurementlab.net/v2/nearest/ndt/ndt7",
    private val onProgress: (phase: Phase, fraction: Float, value: Double) -> Unit = { _, _, _ -> },
) : SpeedRunner {
    @Volatile private var cancelled = false
    @Volatile private var current: WebSocket? = null

    override fun cancel() {
        cancelled = true
        current?.close()
    }

    override fun run(): RunResult {
        val targets = locate()
        var refusal: IOException? = null
        for (t in targets) {
            val down = try {
                download(t.download)
            } catch (e: ConnectFailed) {
                refusal = e // M-Lab lists several servers so that clients can try the next one.
                continue
            }
            val up = try { upload(t.upload) } catch (e: ConnectFailed) { throw IOException(e.message, e) }
            return RunResult(
                Measurement(down.mbps, up.mbps, up.pingMs, up.jitterMs, down.loadedMs, up.loadedMs),
                t.name, down.bytes + up.bytes,
            )
        }
        throw refusal ?: IOException("M-Lab không có máy chủ phù hợp")
    }

    // ---- Finding a server ----

    private class Target(val name: String, val download: URI, val upload: URI)

    private fun locate(): List<Target> {
        checkCancelled()
        val query = "?client_name=$CLIENT" + (site?.let { "&site=$it" } ?: "")
        val c = URL(locateUrl + query).openConnection() as HttpURLConnection
        c.connectTimeout = 7_000
        c.readTimeout = 10_000
        c.setRequestProperty("User-Agent", USER_AGENT)
        try {
            when (val code = c.responseCode) {
                200 -> Unit
                204, 429 -> throw RateLimitedException(null)
                else -> throw IOException("M-Lab trả về lỗi HTTP $code")
            }
            val results = JSONObject(c.inputStream.use { it.readBytes().decodeToString() }).getJSONArray("results")
            return (0 until results.length()).mapNotNull { i ->
                val r = results.getJSONObject(i)
                val urls = r.getJSONObject("urls")
                fun url(direction: String): URI? = SCHEMES.firstNotNullOfOrNull { s ->
                    urls.optString("$s:///ndt/v7/$direction").ifEmpty { null }
                }?.let { URI(it + (if ('?' in it) "&" else "?") + "client_name=$CLIENT") }
                val code = Regex("[a-z]{3}\\d{2,}").find(r.optString("machine"))?.value
                val city = r.optJSONObject("location")?.optString("city").orEmpty()
                val name = listOfNotNull("M-Lab", code, city.ifEmpty { null }?.let { "($it)" }).joinToString(" ")
                Target(name, url("download") ?: return@mapNotNull null, url("upload") ?: return@mapNotNull null)
            }
        } catch (e: JSONException) {
            throw IOException("M-Lab trả lời không đúng định dạng", e)
        } finally {
            c.disconnect()
        }
    }

    // ---- Transfers ----

    private class ConnectFailed(cause: IOException) : IOException(cause.message, cause)

    private class Transfer(val mbps: Double, val loadedMs: Double, val bytes: Long, val pingMs: Double = 0.0, val jitterMs: Double = 0.0)

    /** What the server reported at one moment. */
    private class Report(val at: Long, val received: Long, val elapsedUs: Long, val rttMs: Double)

    private fun checkCancelled() { if (cancelled) throw CancellationException("cancelled") }

    private fun parseReport(text: ByteArray): Report? = try {
        JSONObject(text.decodeToString()).optJSONObject("TCPInfo")?.let {
            Report(System.nanoTime(), it.optLong("BytesReceived"), it.optLong("ElapsedTime"), it.optLong("RTT") / 1000.0)
        }
    } catch (_: JSONException) {
        null
    }

    /**
     * Opens [url], runs [body] on its own thread and calls [tick] every 100 ms until the body ends or
     * the time is up. Closing the socket is what stops a body that is blocked in a read or write.
     */
    private fun session(url: URI, body: (WebSocket) -> Unit, tick: (elapsedMs: Long) -> Unit) {
        checkCancelled()
        WebSocket(url, "net.measurementlab.ndt.v7", USER_AGENT).use { ws ->
            current = ws
            try {
                ws.connect()
            } catch (e: IOException) {
                checkCancelled()
                throw ConnectFailed(e)
            }
            val start = System.nanoTime()
            val worker = thread(isDaemon = true, name = "ndt7") {
                try {
                    body(ws)
                } catch (_: IOException) {
                    // The spec asks clients to accept abrupt endings; the byte counts decide.
                } catch (_: InterruptedException) {
                }
            }
            while (worker.isAlive) {
                worker.join(100)
                checkCancelled()
                val t = (System.nanoTime() - start) / 1_000_000
                if (t > MAX_MS) break
                tick(t)
            }
            ws.close()
            worker.interrupt()
            worker.join(2_000)
        }
    }

    private fun download(url: URI): Transfer {
        val moved = AtomicLong()
        val rtts = LinkedBlockingQueue<Report>()
        val samples = ArrayList<Pair<Long, Long>>() // time, bytes
        session(url, body = { ws ->
            while (true) {
                val m = ws.read { moved.addAndGet(it.toLong()) } ?: continue
                when (m.opcode) {
                    WebSocket.TEXT -> parseReport(m.payload)?.let(rtts::add)
                    WebSocket.PING -> ws.write(WebSocket.frame(WebSocket.PONG, m.payload))
                    WebSocket.CLOSE -> { ws.write(WebSocket.frame(WebSocket.CLOSE, m.payload)); return@session }
                }
            }
        }) { t ->
            samples += System.nanoTime() to moved.get()
            onProgress(Phase.DOWNLOAD, fraction(t), recentSpeed(samples))
        }
        val first = samples.firstOrNull() ?: throw IOException(LOST)
        val warm = samples.firstOrNull { it.first - first.first >= WARMUP_NS } ?: throw IOException(LOST)
        // Up to the last growth: the server may go quiet before it hangs up.
        val end = samples.first { it.second == samples.last().second }
        if (end.first <= warm.first || end.second <= warm.second) throw IOException(LOST)
        val loaded = rtts.filter { it.at >= warm.first && it.rttMs > 0 }.map { it.rttMs }
        return Transfer(mbps(end.second - warm.second, end.first - warm.first), median(loaded), moved.get())
    }

    private fun upload(url: URI): Transfer {
        val sent = AtomicLong()
        val reports = LinkedBlockingQueue<Report>()
        val pings = LinkedBlockingQueue<Double>()
        var sendingSince = 0L
        session(url, body = { ws ->
            val pongs = LinkedBlockingQueue<Long>()
            thread(isDaemon = true, name = "ndt7-reader") {
                try {
                    while (true) {
                        val m = ws.read {} ?: continue
                        when (m.opcode) {
                            WebSocket.TEXT -> parseReport(m.payload)?.let(reports::add)
                            WebSocket.PING -> ws.write(WebSocket.frame(WebSocket.PONG, m.payload))
                            WebSocket.PONG -> if (m.payload.size == 8) {
                                pongs += System.nanoTime() - ByteBuffer.wrap(m.payload).long
                            }
                            WebSocket.CLOSE -> break
                        }
                    }
                } catch (_: IOException) {
                }
                ws.close() // Frees the writer if the server hung up first.
            }
            val start = System.nanoTime()
            fun elapsedMs() = (System.nanoTime() - start) / 1_000_000
            while (pings.size < PINGS && elapsedMs() < PING_MS) {
                ws.write(WebSocket.frame(WebSocket.PING, ByteBuffer.allocate(8).putLong(System.nanoTime()).array()))
                val rtt = pongs.poll(1, TimeUnit.SECONDS) ?: break
                pings += rtt / 1e6
                onProgress(Phase.LATENCY, pings.size.toFloat() / PINGS, median(pings.toList()))
            }
            synchronized(reports) { sendingSince = System.nanoTime() }
            var size = 1 shl 13
            var frame = WebSocket.frame(WebSocket.BINARY, Random.nextBytes(size))
            while (elapsedMs() < TEST_MS) {
                ws.write(frame)
                val total = sent.addAndGet(size.toLong())
                if (size < MAX_MESSAGE && size < total / 16) {
                    size *= 2
                    frame = WebSocket.frame(WebSocket.BINARY, Random.nextBytes(size))
                }
            }
            ws.write(WebSocket.frame(WebSocket.CLOSE, byteArrayOf(0x03, 0xE8.toByte())))
        }) { t ->
            val since = synchronized(reports) { sendingSince }
            if (since > 0) {
                val r = reports.toList()
                val last = r.lastOrNull()
                val before = r.lastOrNull { last != null && last.elapsedUs - it.elapsedUs >= 700_000 } ?: r.firstOrNull()
                onProgress(Phase.UPLOAD, fraction(t), if (last == null || before == null) 0.0 else speed(before, last))
            }
        }
        val all = reports.toList()
        val since = synchronized(reports) { sendingSince }
        val warm = all.firstOrNull { since > 0 && it.at - since >= WARMUP_NS }
        val last = all.lastOrNull()
        if (warm == null || last == null || last.received <= warm.received) throw IOException(LOST)
        val idle = pings.toList()
        val jitter = idle.zipWithNext { a, b -> abs(a - b) }.average().takeIf { !it.isNaN() } ?: 0.0
        val loaded = all.filter { it.at >= warm.at && it.rttMs > 0 }.map { it.rttMs }
        return Transfer(speed(warm, last), median(loaded), sent.get(), median(idle), jitter)
    }

    private fun fraction(ms: Long) = (ms.toFloat() / TEST_MS).coerceAtMost(1f)

    private fun speed(a: Report, b: Report) = mbps(b.received - a.received, (b.elapsedUs - a.elapsedUs) * 1000)

    private fun recentSpeed(samples: List<Pair<Long, Long>>): Double {
        val last = samples.last()
        val from = samples[maxOf(0, samples.size - 11)]
        return mbps(last.second - from.second, last.first - from.first)
    }

    private companion object {
        const val CLIENT = "ivi-speedtest"
        const val USER_AGENT = "ivi-speedtest/1.0"
        const val LOST = "Mất kết nối khi đang đo"
        const val TEST_MS = 10_000L
        /** The server may take a little longer than 10 s to finish; the spec allows 13 s. */
        const val MAX_MS = 13_000L
        const val WARMUP_NS = 2_000_000_000L
        const val PINGS = 10
        const val PING_MS = 2_000L
        const val MAX_MESSAGE = 1 shl 20
        val SCHEMES = listOf("wss", "ws")
    }
}
