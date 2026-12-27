package vn.ivispeed.core

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread
import kotlin.test.*

/** A small ndt7 server: paced download, counted upload, reports and pongs. */
private class FakeMlab(val bytesPerSecond: Int, val pongDelayMs: Long = 20, val locateStatus: Int = 200) : AutoCloseable {
    private val server = ServerSocket(0)
    val locateUrl = "http://127.0.0.1:${server.localPort}/v2/nearest/ndt/ndt7"
    @Volatile var locateQuery = ""

    init {
        thread(isDaemon = true) {
            try { while (true) { val s = server.accept(); thread(isDaemon = true) { s.use { try { handle(it) } catch (_: IOException) { } } } } } catch (_: IOException) { }
        }
    }

    override fun close() = server.close()

    private fun handle(s: Socket) {
        val input = DataInputStream(s.getInputStream().buffered())
        val lines = generateSequence { @Suppress("DEPRECATION") input.readLine()?.ifEmpty { null } }.toList()
        val path = lines[0].split(' ')[1]
        val out = s.getOutputStream()
        if ("/v2/" in path) {
            locateQuery = path.substringAfter('?')
            val at = "ws://127.0.0.1:${server.localPort}/ndt/v7"
            fun result(base: String) = """{"machine":"mlab2-sin02.mlab-oti.measurement-lab.org","location":{"city":"Singapore","country":"SG"},
                "urls":{"ws:///ndt/v7/download":"$base/download?access_token=x","ws:///ndt/v7/upload":"$base/upload?access_token=x"}}"""
            // The first server is down, so the client has to move on to the second.
            val body = """{"results":[${result("ws://127.0.0.1:1/ndt/v7")},${result(at)}]}""".toByteArray()
            val b = if (locateStatus == 200) body else ByteArray(0)
            out.write("HTTP/1.1 $locateStatus X\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray() + b)
            return
        }
        assertTrue("access_token=x&client_name=ivi-speedtest" in path)
        val key = lines.first { it.startsWith("Sec-WebSocket-Key") }.substringAfter(": ")
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        out.write("HTTP/1.1 101 X\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: net.measurementlab.ndt.v7\r\n\r\n".toByteArray())
        if ("/download" in path) download(out) else upload(input, out)
    }

    private fun frame(out: OutputStream, opcode: Int, payload: ByteArray) = synchronized(out) {
        val n = payload.size
        val head = if (n < 126) byteArrayOf((0x80 or opcode).toByte(), n.toByte())
        else byteArrayOf((0x80 or opcode).toByte(), 126, (n shr 8).toByte(), n.toByte())
        out.write(head + payload)
    }

    private fun report(received: Long, start: Long) =
        """{"TCPInfo":{"BytesReceived":$received,"ElapsedTime":${(System.nanoTime() - start) / 1000},"RTT":55000,"MinRTT":20000}}""".toByteArray()

    private fun pace(done: Long, start: Long) {
        val due = done * 1000 / bytesPerSecond - (System.nanoTime() - start) / 1_000_000
        if (due > 0) Thread.sleep(due)
    }

    private fun download(out: OutputStream) {
        val start = System.nanoTime()
        var done = 0L
        var i = 0
        while (System.nanoTime() - start < 10_000_000_000) {
            frame(out, 2, ByteArray(32768)); done += 32768
            if (i++ % 20 == 0) { frame(out, 1, report(0, start)); frame(out, 9, byteArrayOf(1)) }
            pace(done, start)
        }
        frame(out, 8, byteArrayOf(3, 0xE8.toByte()))
    }

    private fun upload(input: DataInputStream, out: OutputStream) {
        val start = System.nanoTime()
        var got = 0L
        var dataStart = 0L
        var lastReport = 0L
        while (true) {
            val opcode = input.readUnsignedByte() and 15
            val b = input.readUnsignedByte()
            check(b and 0x80 != 0) { "client frames must be masked" }
            val n = when (val l = b and 127) { 126 -> input.readUnsignedShort(); 127 -> input.readLong().toInt(); else -> l }
            val mask = ByteArray(4).also { input.readFully(it) }
            if (opcode == 9) {
                val p = ByteArray(n).also { input.readFully(it) }
                Thread.sleep(pongDelayMs)
                frame(out, 10, ByteArray(n) { (p[it].toInt() xor mask[it and 3].toInt()).toByte() })
                continue
            }
            if (opcode == 8) return
            if (dataStart == 0L) dataStart = System.nanoTime()
            var left = n
            val buf = ByteArray(16384)
            while (left > 0) {
                val k = input.read(buf, 0, minOf(left, buf.size)); if (k < 0) return
                left -= k; got += k
                pace(got, dataStart)
                if (System.nanoTime() - lastReport > 250_000_000) { lastReport = System.nanoTime(); frame(out, 1, report(got, start)) }
            }
        }
    }
}

class Ndt7TestTest {
    private fun assertBetween(low: Double, high: Double, v: Double) = assertTrue(v in low..high, "$v not in $low..$high")

    @Test fun measuresAKnownRate() = FakeMlab(5_000_000).use { m -> // 40 Mbps
        val phases = LinkedHashSet<Phase>()
        val r = Ndt7Test("sin02", m.locateUrl) { p, _, _ -> phases += p }.run()
        println(r)
        assertBetween(38.0, 42.0, r.measurement.downMbps)
        assertBetween(38.0, 42.0, r.measurement.upMbps)
        assertBetween(19.0, 30.0, r.measurement.pingMs)
        assertEquals(55.0, r.measurement.loadedDownMs)
        assertEquals(55.0, r.measurement.loadedUpMs)
        assertEquals("M-Lab sin02 (Singapore)", r.server)
        assertEquals("client_name=ivi-speedtest&site=sin02", m.locateQuery)
        assertEquals(listOf(Phase.DOWNLOAD, Phase.LATENCY, Phase.UPLOAD), phases.toList())
    }

    @Test fun measuresASlowUplink() = FakeMlab(125_000, pongDelayMs = 80).use { m -> // 1 Mbps
        val r = Ndt7Test(null, m.locateUrl).run()
        println(r)
        assertBetween(0.9, 1.1, r.measurement.downMbps)
        assertBetween(0.9, 1.1, r.measurement.upMbps)
    }

    @Test fun reportsNoCapacity() = FakeMlab(1_000_000, locateStatus = 204).use { m ->
        assertFailsWith<RateLimitedException> { Ndt7Test(null, m.locateUrl).run() }
        Unit
    }

    @Test fun cancelStopsQuickly() = FakeMlab(1_000_000).use { m ->
        val test = Ndt7Test(null, m.locateUrl)
        thread { Thread.sleep(3_000); test.cancel() }
        val start = System.nanoTime()
        assertFailsWith<CancellationException> { test.run() }
        assertBetween(2.5, 4.0, (System.nanoTime() - start) / 1e9)
    }
}
