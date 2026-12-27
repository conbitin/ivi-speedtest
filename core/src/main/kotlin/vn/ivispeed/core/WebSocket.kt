package vn.ivispeed.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/** The part of RFC 6455 that ndt7 needs. Binary data is counted as it arrives and never stored. */
internal class WebSocket(private val url: URI, private val protocol: String, private val userAgent: String) : Closeable {
    private val socket = Socket()
    private lateinit var stream: Socket
    private lateinit var input: DataInputStream

    class Message(val opcode: Int, val payload: ByteArray)

    /** Blocks until the connection is upgraded. [close] from another thread interrupts it. */
    fun connect() {
        val secure = url.scheme == "wss"
        val port = if (url.port > 0) url.port else if (secure) 443 else 80
        socket.tcpNoDelay = true
        socket.soTimeout = 10_000
        socket.connect(InetSocketAddress(url.host, port), 7_000)
        stream = if (!secure) socket else {
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, url.host, port, true).also {
                it as SSLSocket
                // A bare SSLSocket checks the certificate but not the host name, unless told to.
                it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.startHandshake()
            }
        }
        input = DataInputStream(BufferedInputStream(stream.getInputStream(), 256 * 1024))

        val key = Base64.getEncoder().encodeToString(Random.nextBytes(16))
        val target = url.rawPath + (url.rawQuery?.let { "?$it" } ?: "")
        val host = if (url.port > 0) "${url.host}:${url.port}" else url.host
        write(
            ("GET $target HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: $protocol\r\n" +
                "User-Agent: $userAgent\r\n\r\n").toByteArray(),
        )
        val status = readLine().split(' ').getOrNull(1)
        val headers = generateSequence { readLine().ifEmpty { null } }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        if (status != "101") throw IOException("HTTP $status")
        val digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray())
        if (headers["sec-websocket-accept"] != Base64.getEncoder().encodeToString(digest) ||
            headers["sec-websocket-protocol"] != protocol
        ) throw IOException("Máy chủ trả lời sai giao thức")
    }

    private fun readLine(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.readUnsignedByte()
            if (b == '\n'.code) return out.toString("ISO-8859-1").trimEnd('\r')
            if (out.size() > 8192) throw IOException("Máy chủ trả lời sai giao thức")
            out.write(b)
        }
    }

    private val scratch = ByteArray(64 * 1024)
    private val text = ByteArrayOutputStream()
    private var messageOpcode = 0

    /** Reads one frame. Returns a complete text or control message, or null for anything else. */
    fun read(onBinary: (Int) -> Unit): Message? {
        val first = input.readUnsignedByte()
        val second = input.readUnsignedByte()
        val opcode = first and 0x0F
        val length = when (val n = second and 0x7F) {
            126 -> input.readUnsignedShort().toLong()
            127 -> input.readLong()
            else -> n.toLong()
        }
        if (second and 0x80 != 0 || length < 0) throw IOException("Khung dữ liệu không hợp lệ")
        if (opcode >= 8) {
            if (length > 125) throw IOException("Khung dữ liệu không hợp lệ")
            return Message(opcode, ByteArray(length.toInt()).also { input.readFully(it) })
        }
        if (opcode != 0) { messageOpcode = opcode; text.reset() }
        if (messageOpcode == TEXT) {
            if (text.size() + length > 1 shl 20) throw IOException("Khung dữ liệu không hợp lệ")
            text.write(ByteArray(length.toInt()).also { input.readFully(it) })
            return if (first and 0x80 != 0) Message(TEXT, text.toByteArray()) else null
        }
        var left = length
        while (left > 0) {
            val n = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (n < 0) throw EOFException()
            onBinary(n)
            left -= n
        }
        return null
    }

    /** Sends a frame made by [frame]. Frames from different threads do not mix. */
    @Synchronized fun write(bytes: ByteArray) {
        stream.getOutputStream().apply { write(bytes); flush() }
    }

    override fun close() {
        // Closing only the TCP socket: closing TLS politely could block on a full send buffer.
        socket.close()
    }

    companion object {
        const val TEXT = 1
        const val BINARY = 2
        const val CLOSE = 8
        const val PING = 9
        const val PONG = 10
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** A masked client frame, ready to send as often as needed. */
        fun frame(opcode: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 14)
            out.write(0x80 or opcode)
            when {
                payload.size < 126 -> out.write(0x80 or payload.size)
                payload.size < 1 shl 16 -> { out.write(0x80 or 126); for (s in intArrayOf(8, 0)) out.write(payload.size shr s) }
                else -> { out.write(0x80 or 127); for (s in 56 downTo 0 step 8) out.write((payload.size.toLong() shr s).toInt()) }
            }
            val mask = Random.nextBytes(4)
            out.write(mask)
            out.write(ByteArray(payload.size) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() })
            return out.toByteArray()
        }
    }
}
