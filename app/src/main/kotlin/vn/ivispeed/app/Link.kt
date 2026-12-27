package vn.ivispeed.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import vn.ivispeed.core.Network

/** The network the test will use. Needs no location or phone permission, so no SSID or 4G/5G. */
data class Link(val network: Network, val detail: String) {
    companion object {
        /** Null when there is no network. */
        fun current(context: Context): Link? {
            val cm = context.getSystemService(ConnectivityManager::class.java)!!
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return null) ?: return null
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Network.VPN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Network.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Network.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Network.ETHERNET
                else -> Network.UNKNOWN
            }
            val wifi = when {
                type != Network.WIFI -> null
                Build.VERSION.SDK_INT >= 31 -> caps.transportInfo as? WifiInfo
                else -> @Suppress("DEPRECATION") context.getSystemService(WifiManager::class.java)!!.connectionInfo
            }
            val detail = if (wifi == null) "" else listOfNotNull(
                when (wifi.frequency) {
                    in 2400..2500 -> "2.4 GHz"
                    in 4900..5924 -> "5 GHz"
                    in 5925..7125 -> "6 GHz"
                    else -> null
                },
                "${wifi.rssi} dBm".takeIf { wifi.rssi in -100..-1 },
                "link ${wifi.linkSpeed} Mbps".takeIf { wifi.linkSpeed > 0 },
            ).joinToString(" · ")
            return Link(type, detail)
        }
    }
}
