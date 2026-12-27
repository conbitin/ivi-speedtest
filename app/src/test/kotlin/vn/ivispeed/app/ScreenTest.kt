package vn.ivispeed.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.annotation.GraphicsMode
import vn.ivispeed.core.*
import java.io.File
import java.net.ServerSocket

/** Drives the real activity. Screenshots go to app/build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    private val context = RuntimeEnvironment.getApplication()
    private val own = Measurement(243.7, 31.2, 18.4, 2.3, 65.0, 120.0)
    private val phone = Shared(Measurement(310.0, 32.0, 14.0, 2.0, 50.0, 118.0), Device.PHONE, Network.WIFI, ShareCode.serverTag("Cloudflare SGN"))

    private fun seed(device: Device) = Store(context).add(
        Entry(1_766_700_000_000, own, device, Network.WIFI, "5 GHz · -58 dBm · link 433 Mbps", "Cloudflare SGN",
            ShareCode.serverTag("Cloudflare SGN"), 3, 812_000_000, false),
    )

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun MainActivity.all() = views(window.decorView)
    private fun MainActivity.texts() = all().filterIsInstance<TextView>().map { it.text.toString() }
    private fun MainActivity.click(text: String) = all().first { it is TextView && it !is EditText && it.text.toString() == text }.performClick()

    private fun MainActivity.shot(name: String) {
        val m = resources.displayMetrics
        val d = window.decorView
        d.measure(MeasureSpec.makeMeasureSpec(m.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(m.heightPixels, MeasureSpec.EXACTLY))
        d.layout(0, 0, m.widthPixels, m.heightPixels)
        val b = Bitmap.createBitmap(m.widthPixels, m.heightPixels, Bitmap.Config.ARGB_8888)
        d.draw(Canvas(b))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun walk(name: String) {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        a.shot("$name-test")
        a.click("So sánh")
        a.all().filterIsInstance<EditText>().first().setText("AAAA-BBBB-CCCC-DDDD")
        a.all().filterIsInstance<TextView>().last { it.text.toString() == "So sánh" }.performClick()
        assertTrue(a.texts().any { it.startsWith("Mã không đúng") })
        a.all().filterIsInstance<EditText>().first().setText(ShareCode.encode(phone))
        a.all().filterIsInstance<TextView>().last { it.text.toString() == "So sánh" }.performClick()
        assertTrue(a.texts().toString(), a.texts().any { it.startsWith("-21%") })
        a.shot("$name-compare")
        a.click("Lịch sử")
        a.shot("$name-history")
        assertEquals(2, a.texts().count { it == "Chọn" })
        a.click("Máy chủ")
        a.all().filterIsInstance<EditText>().first().setText("192.168.1.10:8080/")
        a.click("Lưu")
        assertEquals("http://192.168.1.10:8080", Store(context).server)
        a.shot("$name-server")
    }

    @Test @Config(sdk = [30], qualifiers = "w1280dp-h720dp-land-car-mdpi")
    fun carLandscapeAndroid11() {
        shadowOf(context.packageManager).setSystemFeature("android.hardware.type.automotive", true)
        seed(Device.IVI)
        walk("car")
    }

    @Test @Config(sdk = [35], qualifiers = "w400dp-h850dp-port-xhdpi")
    fun phonePortrait() { seed(Device.PHONE); walk("phone") }

    @Test @Config(sdk = [26], qualifiers = "w400dp-h850dp-port-mdpi")
    fun oldestPhoneFirstRun() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue(a.texts().any { it.startsWith("Chưa có kết quả") })
    }

    /** Starts a test against a server that never answers, pauses the app, and says whether the test goes on. */
    private fun runsWhilePaused(): Boolean = ServerSocket(0).use { silent ->
        val cm = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, ShadowNetworkCapabilities.newInstance())
        Store(context).server = "http://127.0.0.1:${silent.localPort}"
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        c.get().click("Bắt đầu đo")
        assertTrue(c.get().texts().toString(), "Dừng" in c.get().texts())
        c.pause()
        val still = "Dừng" in c.get().texts()
        c.stop()
        assertTrue("Bắt đầu đo" in c.get().texts())
        still
    }

    @Test @Config(sdk = [30], qualifiers = "w1280dp-h720dp-land-car-mdpi")
    fun carStopsWhenCovered() {
        shadowOf(context.packageManager).setSystemFeature("android.hardware.type.automotive", true)
        assertFalse(runsWhilePaused())
    }

    @Test @Config(sdk = [35]) fun phoneStopsOnlyWhenHidden() = assertTrue(runsWhilePaused())

    @Test @Config(sdk = [30]) fun wifiDetailsOnAndroid11() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(context.getSystemService(WifiManager::class.java).connectionInfo).apply {
            setFrequency(5180); setRssi(-60); setLinkSpeed(433)
        }
        assertEquals(Link(Network.WIFI, "5 GHz · -60 dBm · link 433 Mbps"), Link.current(context))
    }

    @Test @Config(sdk = [30], qualifiers = "w1280dp-h720dp-land-car-mdpi")
    fun asksBeforeMlab() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, ShadowNetworkCapabilities.newInstance())
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        a.click("Bắt đầu đo")
        assertTrue("Dừng" !in a.texts())
        a.shot("car-consent")
        a.click("Không đồng ý")
        assertFalse(Store(context).mlabConsent)
        assertTrue("Bắt đầu đo" in a.texts())
    }

    @Test fun serverAddresses() {
        assertEquals("https://a.example", normalizeServer(" https://a.example/ "))
        assertEquals("mlab", normalizeServer("MLab"))
        assertEquals("mlab:sin02", normalizeServer("mlab:SIN02"))
        assertEquals("http://mlab.example", normalizeServer("mlab.example"))
        assertNull(normalizeServer("ftp://a.example"))
        assertNull(normalizeServer(""))
        assertNull(normalizeServer("two words"))
    }
}
