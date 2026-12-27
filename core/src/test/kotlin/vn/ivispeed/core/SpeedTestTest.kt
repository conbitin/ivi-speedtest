package vn.ivispeed.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*

class SpeedTestTest {
    private val pool = Executors.newCachedThreadPool()
    private var server: HttpServer? = null
    private val transfers = AtomicInteger()

    /** Moves [bytesPerSecond] on each connection and answers pings after [delayMs]. */
    private fun serve(bytesPerSecond: Int, delayMs: Long = 0, status: Int = 200, limitAfter: Int = Int.MAX_VALUE): String {
        fun paced(total: Long, step: (Int) -> Int) {
            val start = System.nanoTime()
            var done = 0L
            while (done < total) {
                val n = step(minOf(total - done, bytesPerSecond / 50L).toInt())
                if (n <= 0) break
                done += n
                val dueMs = done * 1000 / bytesPerSecond - (System.nanoTime() - start) / 1_000_000
                if (dueMs > 0) Thread.sleep(dueMs)
            }
        }
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun handle(path: String, f: (HttpExchange) -> Unit) = s.createContext(path) { x ->
            try { f(x) } catch (_: IOException) { } finally { x.close() }
        }
        handle("/__down") { x ->
            val size = x.requestURI.query.substringAfter("bytes=").toLong()
            if (size == 0L) Thread.sleep(delayMs)
            if (size > 0 && transfers.incrementAndGet() > limitAfter) {
                x.responseHeaders["Retry-After"] = "3480"
                x.sendResponseHeaders(429, -1)
                return@handle
            }
            x.sendResponseHeaders(status, if (size == 0L) -1 else size)
            if (size > 0) paced(size) { n -> x.responseBody.write(ByteArray(n)); n }
        }
        handle("/__up") { x ->
            val buf = ByteArray(bytesPerSecond / 50)
            paced(Long.MAX_VALUE) { n -> x.requestBody.read(buf, 0, n) }
            x.sendResponseHeaders(status, -1)
        }
        s.executor = pool
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}"
    }

    @AfterTest fun stop() { server?.stop(0); pool.shutdownNow() }

    private fun assertBetween(low: Double, high: Double, v: Double) =
        assertTrue(v in low..high, "$v not in $low..$high")

    @Test fun measuresAKnownRate() {
        // 4 connections x 2.5 MB/s = 80 Mbps. Chunks are short, so connections get reused as well.
        val url = serve(2_500_000, delayMs = 20)
        val phases = LinkedHashSet<Phase>()
        val r = SpeedTest(url, TestProfile(4, 6_000, 2_000, 10, 5_000_000)) { p, _, _ -> phases += p }.run()
        println(r)
        assertBetween(72.0, 84.0, r.measurement.downMbps)
        assertBetween(68.0, 88.0, r.measurement.upMbps)
        assertBetween(19.0, 35.0, r.measurement.pingMs)
        assertBetween(19.0, 60.0, r.measurement.loadedDownMs)
        assertBetween(19.0, 60.0, r.measurement.loadedUpMs)
        assertEquals(listOf(Phase.LATENCY, Phase.DOWNLOAD, Phase.UPLOAD), phases.toList())
        assertEquals("127.0.0.1", r.server)
    }

    @Test fun reportsAServerThatRefuses() {
        val e = assertFailsWith<IOException> { SpeedTest(serve(1_000_000, status = 429)).run() }
        assertEquals("HTTP 429", e.message)
    }

    /** Must fail, not report the slower speed of the connections that are left. */
    @Test fun failsWhenLimitedHalfway() {
        val url = serve(2_500_000, limitAfter = 6)
        val e = assertFailsWith<RateLimitedException> { SpeedTest(url, TestProfile(chunkBytes = 5_000_000)).run() }
        assertEquals(3480, e.retryAfterSeconds)
    }

    @Test fun reportsAServerThatIsNotThere() {
        assertFailsWith<IOException> { SpeedTest("http://127.0.0.1:1").run() }
    }

    @Test fun cancelStopsQuickly() {
        val test = SpeedTest(serve(1_000_000), TestProfile(chunkBytes = 5_000_000))
        thread { Thread.sleep(3_000); test.cancel() }
        val start = System.nanoTime()
        assertFailsWith<CancellationException> { test.run() }
        assertBetween(2.5, 4.5, (System.nanoTime() - start) / 1e9)
    }

    /** SERVER_URL=http://localhost:8080 ./gradlew :core:test runs the real profile against a real server. */
    @Test fun realServer() {
        val url = System.getenv("SERVER_URL") ?: return
        val r = SpeedTest(url).run()
        println("REAL $r")
        assertTrue(r.measurement.downMbps > 0 && r.measurement.upMbps > 0)
    }
}
