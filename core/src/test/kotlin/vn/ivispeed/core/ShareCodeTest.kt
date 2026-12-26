package vn.ivispeed.core

import kotlin.math.abs
import kotlin.test.*

class ShareCodeTest {
    private val sample = Shared(
        Measurement(243.7, 31.2, 18.4, 2.3, 65.0, 120.0), Device.IVI, Network.CELLULAR,
        ShareCode.serverTag("Cloudflare SGN"),
    )

    private fun near(expected: Double, actual: Double, tolerance: Double) =
        assertTrue(abs(actual / expected - 1) <= tolerance, "$expected vs $actual")

    @Test fun roundTrip() {
        val code = ShareCode.encode(sample)
        assertTrue(Regex("([0-9A-Z]{4}-){3}[0-9A-Z]{4}").matches(code), code)
        val back = assertNotNull(ShareCode.decode(code))
        near(243.7, back.measurement.downMbps, 0.002)
        near(31.2, back.measurement.upMbps, 0.002)
        near(18.4, back.measurement.pingMs, 0.006)
        near(2.3, back.measurement.jitterMs, 0.02)
        near(65.0, back.measurement.loadedDownMs, 0.02)
        near(120.0, back.measurement.loadedUpMs, 0.02)
        assertEquals(sample.device to sample.network, back.device to back.network)
        assertEquals(sample.serverTag, back.serverTag)
    }

    @Test fun extremes() {
        val m = Measurement(99_999.0, 0.0, 99_999.0, 0.0, 0.0, 99_999.0)
        val back = assertNotNull(ShareCode.decode(ShareCode.encode(sample.copy(measurement = m)))).measurement
        near(10_000.0, back.downMbps, 1e-9)
        assertEquals(0.0, back.upMbps)
        near(10_000.0, back.loadedUpMs, 1e-9)
    }

    @Test fun acceptsHowPeopleType() {
        val code = ShareCode.encode(sample)
        assertEquals(ShareCode.decode(code), ShareCode.decode(code.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')))
    }

    @Test fun rejectsEveryTypoAndSwap() {
        val code = ShareCode.encode(sample).replace("-", "")
        for (i in code.indices) for (c in "0123456789ABCDEFGHJKMNPQRSTVWXYZ") {
            if (c != code[i]) assertNull(ShareCode.decode(code.replaceRange(i, i + 1, "$c")))
        }
        for (i in 0 until code.length - 1) if (code[i] != code[i + 1]) {
            assertNull(ShareCode.decode(code.substring(0, i) + code[i + 1] + code[i] + code.substring(i + 2)))
        }
        assertNull(ShareCode.decode(""))
        assertNull(ShareCode.decode("hello"))
    }

    @Test fun medianIgnoresOutlierAndMissingLoadedLatency() {
        val a = sample.measurement
        val m = medianOf(listOf(a, a.copy(downMbps = 1.0, loadedUpMs = 0.0), a.copy(downMbps = 250.0)))
        assertEquals(243.7, m.downMbps)
        assertEquals(120.0, m.loadedUpMs)
    }
}
