package vn.ivispeed.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import vn.ivispeed.core.Device
import vn.ivispeed.core.Measurement
import vn.ivispeed.core.Network
import vn.ivispeed.core.ShareCode
import vn.ivispeed.core.Shared

/** M-Lab, near the user. "mlab:sin02" picks one site; anything else is the URL of a private server. */
const val DEFAULT_SERVER = "mlab"

/** One line of history: measured here, or typed in from another device's code. */
data class Entry(
    val time: Long,
    val measurement: Measurement,
    val device: Device,
    val network: Network,
    /** Link facts such as "5 GHz · -58 dBm". Empty for imported results. */
    val link: String,
    /** Empty for imported results; a code only carries [serverTag]. */
    val server: String,
    val serverTag: Int,
    val runs: Int,
    val bytes: Long,
    val imported: Boolean,
) {
    val code: String get() = ShareCode.encode(Shared(measurement, device, network, serverTag))
}

class Store(context: Context) {
    private val prefs = context.getSharedPreferences("speedtest", Context.MODE_PRIVATE)

    var server: String
        get() = prefs.getString("server", DEFAULT_SERVER)!!
        set(v) = prefs.edit().putString("server", v).apply()

    /** M-Lab publishes results and IP addresses, so the user has to agree first. */
    var mlabConsent: Boolean
        get() = prefs.getBoolean("mlabConsent", false)
        set(v) = prefs.edit().putBoolean("mlabConsent", v).apply()

    var threeRuns: Boolean
        get() = prefs.getBoolean("threeRuns", false)
        set(v) = prefs.edit().putBoolean("threeRuns", v).apply()

    /** Newest first. */
    var entries: List<Entry> = load()
        private set

    fun add(e: Entry) = save((listOf(e) + entries).take(MAX))
    fun remove(e: Entry) = save(entries - e)

    private fun save(list: List<Entry>) {
        entries = list
        prefs.edit().putString("entries", JSONArray(list.map(::toJson)).toString()).apply()
    }

    private fun load(): List<Entry> {
        val array = JSONArray(prefs.getString("entries", "[]"))
        return List(array.length()) { fromJson(array.getJSONObject(it)) }
    }

    private fun toJson(e: Entry) = JSONObject().apply {
        val m = e.measurement
        put("time", e.time)
        put("m", JSONArray(listOf(m.downMbps, m.upMbps, m.pingMs, m.jitterMs, m.loadedDownMs, m.loadedUpMs)))
        put("device", e.device.name)
        put("network", e.network.name)
        put("link", e.link)
        put("server", e.server)
        put("tag", e.serverTag)
        put("runs", e.runs)
        put("bytes", e.bytes)
        put("imported", e.imported)
    }

    private fun fromJson(o: JSONObject): Entry {
        val m = o.getJSONArray("m")
        return Entry(
            o.getLong("time"),
            Measurement(m.getDouble(0), m.getDouble(1), m.getDouble(2), m.getDouble(3), m.getDouble(4), m.getDouble(5)),
            Device.valueOf(o.getString("device")), Network.valueOf(o.getString("network")),
            o.getString("link"), o.getString("server"), o.getInt("tag"), o.getInt("runs"),
            o.getLong("bytes"), o.getBoolean("imported"),
        )
    }

    private companion object { const val MAX = 200 }
}
