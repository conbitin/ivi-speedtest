package vn.ivispeed.core

enum class Device(val label: String) { PHONE("Smartphone"), IVI("IVI"), OTHER("Khác") }

enum class Network(val label: String) {
    UNKNOWN("Không rõ"), WIFI("Wi-Fi"), CELLULAR("Di động"), ETHERNET("Ethernet"), VPN("VPN")
}

/** Speeds in Mbps (10^6 bit/s), latencies in ms. Loaded latency is 0 when it could not be measured. */
data class Measurement(
    val downMbps: Double,
    val upMbps: Double,
    val pingMs: Double,
    val jitterMs: Double,
    val loadedDownMs: Double,
    val loadedUpMs: Double,
)

fun median(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val s = values.sorted()
    val m = s.size / 2
    return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
}

/** Median of each metric over several runs, so one unlucky run does not decide a comparison. */
fun medianOf(runs: List<Measurement>): Measurement {
    require(runs.isNotEmpty())
    fun pick(f: (Measurement) -> Double) = median(runs.map(f))
    // A run that could not measure loaded latency reports 0; leave it out.
    fun pickMeasured(f: (Measurement) -> Double) = median(runs.map(f).filter { it > 0 })
    return Measurement(
        pick { it.downMbps }, pick { it.upMbps }, pick { it.pingMs }, pick { it.jitterMs },
        pickMeasured { it.loadedDownMs }, pickMeasured { it.loadedUpMs },
    )
}

internal fun mbps(bytes: Long, nanos: Long) = if (nanos <= 0) 0.0 else bytes * 8_000.0 / nanos
