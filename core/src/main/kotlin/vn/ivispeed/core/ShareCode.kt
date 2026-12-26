package vn.ivispeed.core

import java.math.BigInteger
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** What a code carries. [serverTag] is an 8-bit hash used only to warn when servers differ. */
data class Shared(
    val measurement: Measurement,
    val device: Device,
    val network: Network,
    val serverTag: Int,
)

/**
 * A result as 16 typeable characters, so an IVI and a phone can be compared without sharing a
 * network, an account or a backend.
 *
 * Values are quantised on a log scale: speeds to within 0.2 %, ping 0.6 %, the rest 2 %.
 */
object ShareCode {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ" // Crockford: no I, L, O, U
    private const val LENGTH = 16
    private const val VERSION = 0

    private class Scale(val bits: Int, val min: Double, val max: Double) {
        private val steps = (1 shl bits) - 2
        fun encode(v: Double): Int =
            if (v <= 0) 0 else 1 + (ln(v.coerceIn(min, max) / min) / ln(max / min) * steps).roundToInt()
        fun decode(q: Int): Double =
            if (q == 0) 0.0 else min * exp((q - 1).toDouble() / steps * ln(max / min))
    }

    private val speed = Scale(12, 0.01, 10_000.0)
    private val ping = Scale(10, 0.1, 10_000.0)
    private val jitter = Scale(8, 0.1, 1_000.0)
    private val loaded = Scale(8, 1.0, 10_000.0)

    fun serverTag(server: String): Int = checksum(server.lowercase().toByteArray())

    fun encode(s: Shared): String {
        var acc = BigInteger.ZERO
        fun put(value: Int, bits: Int) { acc = acc.shiftLeft(bits).or(BigInteger.valueOf(value.toLong())) }
        val m = s.measurement
        put(VERSION, 1)
        put(speed.encode(m.downMbps), speed.bits)
        put(speed.encode(m.upMbps), speed.bits)
        put(ping.encode(m.pingMs), ping.bits)
        put(jitter.encode(m.jitterMs), jitter.bits)
        put(loaded.encode(m.loadedDownMs), loaded.bits)
        put(loaded.encode(m.loadedUpMs), loaded.bits)
        put(s.device.ordinal, 2)
        put(s.network.ordinal, 3)
        put(s.serverTag and 0xFF, 8)
        put(payloadChecksum(acc), 8)
        val chars = CharArray(LENGTH) { i ->
            ALPHABET[acc.shiftRight(5 * (LENGTH - 1 - i)).and(BigInteger.valueOf(31)).toInt()]
        }
        return String(chars).chunked(4).joinToString("-")
    }

    /** Returns null for anything that is not a valid code, including a mistyped one. */
    fun decode(text: String): Shared? {
        val clean = text.uppercase().filter { it.isLetterOrDigit() }
            .replace('O', '0').replace('I', '1').replace('L', '1')
        if (clean.length != LENGTH) return null
        var acc = BigInteger.ZERO
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            acc = acc.shiftLeft(5).or(BigInteger.valueOf(v.toLong()))
        }
        fun take(bits: Int): Int {
            val v = acc.and(BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)).toInt()
            acc = acc.shiftRight(bits)
            return v
        }
        val sum = take(8)
        if (sum != payloadChecksum(acc)) return null
        val tag = take(8)
        val network = Network.entries.getOrNull(take(3)) ?: return null
        val device = Device.entries.getOrNull(take(2)) ?: return null
        val loadedUp = loaded.decode(take(loaded.bits))
        val loadedDown = loaded.decode(take(loaded.bits))
        val jit = jitter.decode(take(jitter.bits))
        val png = ping.decode(take(ping.bits))
        val up = speed.decode(take(speed.bits))
        val down = speed.decode(take(speed.bits))
        if (take(1) != VERSION) return null
        return Shared(Measurement(down, up, png, jit, loadedDown, loadedUp), device, network, tag)
    }

    private fun payloadChecksum(v: BigInteger): Int {
        val bytes = ByteArray(9)
        for (i in bytes.indices) bytes[i] = v.shiftRight(8 * i).toByte()
        return checksum(bytes)
    }

    /** CRC-8: catches every single mistyped character and any swap of two neighbours. */
    private fun checksum(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 0x80 != 0) (crc shl 1 xor 0x07) and 0xFF else crc shl 1 }
        }
        return crc
    }
}
