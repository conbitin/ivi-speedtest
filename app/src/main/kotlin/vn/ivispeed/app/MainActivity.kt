package vn.ivispeed.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import vn.ivispeed.core.*
import java.io.IOException
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : Activity() {
    private enum class Tab(val label: String) {
        TEST("Đo"), HISTORY("Lịch sử"), COMPARE("So sánh"), SERVER("Máy chủ")
    }

    private lateinit var store: Store
    private lateinit var root: LinearLayout
    private lateinit var gauge: GaugeView
    private var tab = Tab.TEST
    private var running: SpeedRunner? = null
    private var askingConsent = false
    @Volatile private var stopRequested = false
    private var message: String? = null

    /** Up to two results picked in the history for comparing. */
    private val picked = ArrayList<Entry>()

    private val isCar by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) }
    private val device by lazy {
        val ui = getSystemService(UiModeManager::class.java)!!.currentModeType
        when {
            isCar || ui == Configuration.UI_MODE_TYPE_CAR -> Device.IVI
            packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) -> Device.PHONE
            else -> Device.OTHER
        }
    }

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        gauge = GaugeView(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            // OEMs place system bars on any side, so take whatever the system reports.
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                    )
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
        }
        setContentView(root)
        render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        render()
    }

    /** AAOS covers the app with a translucent screen when the car moves, so it is paused but never stopped. */
    override fun onPause() {
        super.onPause()
        if (isCar && running != null) stopTest("Đã dừng đo vì ứng dụng bị che hoặc xe đang chạy.")
    }

    override fun onStop() {
        super.onStop()
        if (running != null) stopTest("Đã dừng đo vì ứng dụng không còn hiển thị.")
    }

    // ---- Running a test ----

    private fun startTest() {
        val link = Link.current(this)
        if (link == null) { message = "Thiết bị chưa có kết nối mạng."; render(); return }
        val runs = if (store.threeRuns) 3 else 1
        val server = store.server
        if (isMlab(server) && !store.mlabConsent) { askingConsent = true; render(); return }
        message = null
        stopRequested = false
        val tests = List(runs) { i ->
            val progress = { phase: Phase, fraction: Float, value: Double ->
                runOnUiThread { if (running != null) showProgress(phase, fraction, value, i + 1, runs) }
            }
            if (isMlab(server)) Ndt7Test(server.substringAfter(':', "").ifEmpty { null }, onProgress = progress)
            else SpeedTest(server, onProgress = progress)
        }
        running = tests[0]
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gauge.caption = "Đang kết nối"
        render()
        thread(name = "speedtest") {
            try {
                val results = ArrayList<RunResult>()
                var failure: IOException? = null
                for (t in tests) {
                    runOnUiThread { if (running != null) running = t }
                    if (stopRequested) throw CancellationException()
                    try {
                        results += t.run()
                    } catch (e: IOException) {
                        // Keep the runs that did finish.
                        if (results.isEmpty()) throw e
                        failure = e
                        break
                    }
                }
                val measuredBy = results.last().server
                val m = medianOf(results.map { it.measurement })
                val entry = Entry(
                    System.currentTimeMillis(), m, device, link.network, link.detail, measuredBy,
                    ShareCode.serverTag(measuredBy), results.size, results.sumOf { it.bytesUsed }, false,
                )
                val note = failure?.let { "Chỉ đo xong ${results.size}/$runs lần. ${explain(it)}" }
                runOnUiThread { if (running != null) { store.add(entry); finishTest(note) } }
            } catch (_: CancellationException) {
                // stopTest has already updated the screen.
            } catch (e: Exception) {
                runOnUiThread { if (running != null) finishTest(explain(e)) }
            }
        }
    }

    private fun showProgress(phase: Phase, fraction: Float, value: Double, run: Int, runs: Int) {
        gauge.caption = when (phase) {
            Phase.LATENCY -> "Đo độ trễ"
            Phase.DOWNLOAD -> "Tải xuống"
            Phase.UPLOAD -> "Tải lên"
        } + if (runs > 1) " · lần $run/$runs" else ""
        gauge.progress(phase, fraction, value)
    }

    private fun stopTest(why: String?) {
        stopRequested = true
        running?.cancel()
        finishTest(why)
    }

    private fun finishTest(why: String?) {
        running = null
        message = why
        gauge.phase = null
        gauge.caption = "Sẵn sàng"
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
    }

    private fun explain(e: Exception): String = when {
        e is RateLimitedException -> {
            val wait = e.retryAfterSeconds?.let { "sau khoảng ${(it + 59) / 60} phút" } ?: "sau"
            if (isMlab(store.server)) "M-Lab đang quá tải, hoặc thiết bị đã đo quá 40 lần trong ngày. Hãy thử lại sau, hoặc dùng máy chủ riêng ở mục Máy chủ."
            else "Máy chủ đang giới hạn số lần đo. Hãy thử lại $wait, hoặc dùng máy chủ riêng ở mục Máy chủ."
        }
        e.message == "HTTP 403" -> "Máy chủ từ chối cho app đo trên mạng này. Hãy thử mạng khác, hoặc nhập máy chủ riêng ở mục Máy chủ."
        e.message?.startsWith("HTTP") == true -> "Máy chủ trả về lỗi ${e.message}."
        else -> "Không đo được: ${e.message ?: e.javaClass.simpleName}"
    }

    // ---- Screens ----

    private val wide get() = resources.configuration.run { screenWidthDp >= 600 && screenWidthDp > screenHeightDp }

    private fun render() {
        root.removeAllViews()
        (gauge.parent as? ViewGroup)?.removeView(gauge)
        root.addView(tabBar())
        root.addView(
            when {
                askingConsent -> consentScreen()
                tab == Tab.TEST -> testScreen()
                tab == Tab.HISTORY -> historyScreen()
                tab == Tab.COMPARE -> compareScreen()
                else -> serverScreen()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
        )
    }

    private fun tabBar() = LinearLayout(this).apply {
        setPadding(dp(8), dp(4), dp(8), dp(4))
        for (t in Tab.entries) {
            val on = t == tab
            addView(
                button(t.label, if (on) Palette.CARD else Palette.BG, if (on) Palette.DOWN else Palette.MUTED) {
                    hideKeyboard()
                    askingConsent = false
                    tab = t
                    render()
                }.apply { isSelected = on; isEnabled = running == null || on; alpha = if (isEnabled) 1f else 0.4f },
                LinearLayout.LayoutParams(0, touch, 1f),
            )
        }
    }

    private fun consentScreen(): View = scroll(column().apply {
        addView(label("Trước khi đo với M-Lab", 24f, Palette.TEXT))
        addView(label(
            "App đo bằng máy chủ của Measurement Lab (M-Lab), một dự án mở về chất lượng mạng.\n\n" +
                "Với mỗi lần đo, M-Lab lưu và công khai vĩnh viễn kết quả cùng địa chỉ IP công cộng của bạn. Ai cũng xem được dữ liệu này. " +
                "App không gửi tên, vị trí hay mã thiết bị.\n\n" +
                "Chính sách của M-Lab: measurementlab.net/privacy\n" +
                "Chính sách của app: github.com/conbitin/ivi-speedtest, file PRIVACY.md\n\n" +
                "Nếu không đồng ý, bạn có thể dùng máy chủ riêng ở mục Máy chủ.",
            18f, Palette.MUTED,
        ), spaced())
        addView(row(
            button("Đồng ý và đo", Palette.DOWN, Palette.BG) { store.mlabConsent = true; askingConsent = false; startTest() },
            button("Không đồng ý", Palette.TRACK, Palette.TEXT) { askingConsent = false; render() },
            height = touch,
        ), spaced())
    })

    private fun testScreen(): View {
        val last = store.entries.firstOrNull { !it.imported }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            addView(gauge, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            message?.let { addView(label(it, 16f, Palette.BAD).apply { gravity = Gravity.CENTER }, spaced()) }
            addView(
                if (running == null) button("Bắt đầu đo", Palette.DOWN, Palette.BG) { startTest() }
                else button("Dừng", Palette.TRACK, Palette.TEXT) { stopTest(null) },
                spaced(touch),
            )
            addView(
                button(
                    if (store.threeRuns) "Đo 3 lần, lấy trung vị: Bật" else "Đo 3 lần, lấy trung vị: Tắt",
                    Palette.CARD, Palette.TEXT,
                ) { store.threeRuns = !store.threeRuns; render() }
                    .apply { isEnabled = running == null; alpha = if (isEnabled) 1f else 0.4f },
                spaced(touch),
            )
        }
        val right = column()
        if (last == null) {
            right.addView(label("Chưa có kết quả. Mỗi lần đo mất khoảng 25 giây và tốn data theo tốc độ mạng: ở 100 Mbps là khoảng 250 MB.", 18f, Palette.MUTED))
        } else {
            right.addView(label("Kết quả gần nhất trên máy này", 16f, Palette.MUTED))
            right.addView(resultCard(last), spaced())
            right.addView(codeCard(last), spaced())
        }
        return if (wide) LinearLayout(this).apply {
            addView(left, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(scroll(right), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        } else LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(left, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.15f))
            addView(scroll(right), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    private fun resultCard(e: Entry) = card().apply {
        val m = e.measurement
        addView(row(
            stat("Tải xuống", speedText(m.downMbps), "Mbps", Palette.DOWN),
            stat("Tải lên", speedText(m.upMbps), "Mbps", Palette.UP),
        ))
        addView(row(
            stat("Ping", ms(m.pingMs), "ms", Palette.PING),
            stat("Jitter", ms(m.jitterMs), "ms", Palette.PING),
        ), spaced())
        addView(row(
            stat("Ping khi tải xuống", ms(m.loadedDownMs), "ms", Palette.TEXT, 22f),
            stat("Ping khi tải lên", ms(m.loadedUpMs), "ms", Palette.TEXT, 22f),
        ), spaced())
        addView(label(describe(e), 14f, Palette.MUTED), spaced())
    }

    private fun codeCard(e: Entry) = card().apply {
        addView(label("Mã so sánh", 14f, Palette.MUTED))
        addView(label(e.code, 24f, Palette.TEXT).apply { typeface = Typeface.MONOSPACE })
        addView(label("Nhập mã này ở mục So sánh trên thiết bị kia.", 14f, Palette.MUTED))
        if (!isCar) addView(button("Chia sẻ", Palette.TRACK, Palette.TEXT) { share(e) }, spaced(touch))
    }

    private fun historyScreen(): View {
        val col = column()
        if (store.entries.isEmpty()) col.addView(label("Chưa có kết quả nào.", 18f, Palette.MUTED))
        else col.addView(label("Chọn hai kết quả để so sánh.", 16f, Palette.MUTED))
        for (e in store.entries) {
            val on = e in picked
            col.addView(card().apply {
                val m = e.measurement
                addView(label("↓ ${speedText(m.downMbps)}   ↑ ${speedText(m.upMbps)} Mbps   ping ${ms(m.pingMs)} ms", 20f, Palette.TEXT))
                addView(label(describe(e), 14f, Palette.MUTED))
                addView(row(
                    button(if (on) "Đã chọn" else "Chọn", if (on) Palette.DOWN else Palette.TRACK, if (on) Palette.BG else Palette.TEXT) {
                        if (on) picked -= e else { if (picked.size == 2) picked.removeAt(0); picked += e }
                        if (picked.size == 2) tab = Tab.COMPARE
                        render()
                    },
                    button("Xóa", Palette.TRACK, Palette.BAD) { picked -= e; store.remove(e); render() },
                    height = touch,
                ), spaced())
            }, spaced())
        }
        return scroll(col)
    }

    private fun compareScreen(): View {
        val col = column()
        val error = label("", 16f, Palette.BAD).apply { visibility = View.GONE }
        val input = field("Mã 16 ký tự", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val submit = {
            val s = ShareCode.decode(input.text.toString())
            if (s == null) {
                error.text = "Mã không đúng. Hãy kiểm tra lại từng ký tự."
                error.visibility = View.VISIBLE
            } else {
                val e = Entry(System.currentTimeMillis(), s.measurement, s.device, s.network, "", "", s.serverTag, 0, 0, true)
                store.add(e)
                picked.clear()
                hideKeyboard()
                render()
            }
        }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        col.addView(row(input, button("So sánh", Palette.DOWN, Palette.BG) { submit() }, height = touch, weights = floatArrayOf(2f, 1f)))
        col.addView(error, spaced())

        val pair = if (picked.size == 2) picked.toList() else listOfNotNull(
            store.entries.firstOrNull { !it.imported }, store.entries.firstOrNull { it.imported },
        )
        if (pair.size < 2) {
            col.addView(label("Đo trên cả hai thiết bị, rồi nhập mã của thiết bị kia vào ô trên. Bạn cũng có thể chọn hai kết quả trong Lịch sử.", 18f, Palette.MUTED), spaced())
        } else {
            // The IVI goes first, so every difference reads as "IVI against the other one".
            col.addView(comparison(pair.sortedBy { it.device != Device.IVI }), spaced())
        }
        return scroll(col)
    }

    private fun comparison(pair: List<Entry>): View = card().apply {
        val (a, b) = pair
        var nameA = a.device.label
        var nameB = b.device.label
        if (nameA == nameB) { nameA += " (1)"; nameB += " (2)" }
        addView(row(
            label("● $nameA\n${a.network.label}", 18f, Palette.DOWN),
            label("● $nameB\n${b.network.label}", 18f, Palette.UP),
        ))
        for (note in listOfNotNull(
            "Hai kết quả dùng máy chủ khác nhau, nên chênh lệch có thể do máy chủ.".takeIf { a.serverTag != b.serverTag },
            "Hai thiết bị dùng loại mạng khác nhau, nên chênh lệch không chỉ do thiết bị.".takeIf { a.network != b.network },
        )) addView(label("⚠ $note", 15f, Palette.PING), spaced())

        fun metric(name: String, unit: String, x: Double, y: Double, higherIsBetter: Boolean, format: (Double) -> String) {
            if (x <= 0 || y <= 0) return
            val pct = (x - y) / y * 100
            val verdict = when {
                abs(pct) < NOISE_PERCENT -> "tương đương"
                (pct > 0) == higherIsBetter -> "$nameA tốt hơn"
                else -> "$nameA kém hơn"
            }
            addView(label("$name: ${format(x)} và ${format(y)} $unit", 18f, Palette.TEXT), spaced())
            addView(PairBars(context, x, y), LinearLayout.LayoutParams(MATCH_PARENT, dp(28)).apply { topMargin = dp(6) })
            addView(label("%+.0f%% · %s".format(pct, verdict), 15f, Palette.MUTED))
        }
        val ma = a.measurement
        val mb = b.measurement
        metric("Tải xuống", "Mbps", ma.downMbps, mb.downMbps, true, ::speedText)
        metric("Tải lên", "Mbps", ma.upMbps, mb.upMbps, true, ::speedText)
        metric("Ping", "ms", ma.pingMs, mb.pingMs, false, ::ms)
        metric("Jitter", "ms", ma.jitterMs, mb.jitterMs, false, ::ms)
        metric("Ping khi tải xuống", "ms", ma.loadedDownMs, mb.loadedDownMs, false, ::ms)
        metric("Ping khi tải lên", "ms", ma.loadedUpMs, mb.loadedUpMs, false, ::ms)
        addView(label("Phần trăm là $nameA so với $nameB. Dưới $NOISE_PERCENT% được coi là tương đương, vì mạng dao động giữa các lần đo.", 14f, Palette.MUTED), spaced())
    }

    private fun serverScreen(): View {
        val col = column()
        val status = label("", 16f, Palette.BAD).apply { visibility = View.GONE }
        val input = field(DEFAULT_SERVER, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        input.setText(store.server)
        fun save(text: String) {
            val url = normalizeServer(text)
            if (url == null) {
                status.text = "Địa chỉ không hợp lệ. Ví dụ: mlab, mlab:sin02 hoặc http://192.168.1.10:8080"
                status.setTextColor(Palette.BAD)
            } else {
                store.server = url
                input.setText(url)
                status.text = "Đã lưu."
                status.setTextColor(Palette.DOWN)
                hideKeyboard()
            }
            status.visibility = View.VISIBLE
        }
        col.addView(label("Máy chủ đo", 20f, Palette.TEXT))
        col.addView(input, spaced(touch))
        col.addView(row(
            button("Lưu", Palette.DOWN, Palette.BG) { save(input.text.toString()) },
            button("Mặc định", Palette.TRACK, Palette.TEXT) { save(DEFAULT_SERVER) },
            height = touch,
        ), spaced())
        col.addView(status, spaced())
        col.addView(label("\"mlab\" là máy chủ M-Lab gần bạn. Nếu hai thiết bị được đưa tới hai điểm đo khác nhau, hãy nhập mã điểm đo ghi trong kết quả lên cả hai máy, ví dụ mlab:sin02.\n\nĐể chỉ đo Wi-Fi trên xe, hãy chạy tools/server.py trên máy tính cắm dây trong cùng mạng rồi nhập địa chỉ của máy đó.", 16f, Palette.MUTED), spaced())
        return scroll(col)
    }

    // ---- Small helpers ----

    private fun describe(e: Entry) = listOf(
        SimpleDateFormat("HH:mm dd/MM", Locale.ROOT).format(Date(e.time)),
        e.device.label, e.network.label, e.link, e.server,
        if (e.runs > 1) "trung vị ${e.runs} lần" else "",
        if (e.bytes > 0) "tốn ${e.bytes / 1_000_000} MB" else "",
        if (e.imported) "nhập từ mã" else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    private fun share(e: Entry) {
        val m = e.measurement
        val text = "${e.device.label} · ${e.network.label}\nTải xuống ${speedText(m.downMbps)} Mbps, tải lên ${speedText(m.upMbps)} Mbps\n" +
            "Ping ${ms(m.pingMs)} ms, jitter ${ms(m.jitterMs)} ms\nMã so sánh: ${e.code}"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    private fun ms(v: Double) = if (v <= 0) "–" else if (v < 10) "%.1f".format(v) else "%.0f".format(v)

    private fun hideKeyboard() =
        getSystemService(InputMethodManager::class.java)!!.hideSoftInputFromWindow(root.windowToken, 0)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Car design guidelines ask for 76 dp targets; phones for 48. */
    private val touch get() = dp(if (isCar) 76 else 52)

    private fun spaced(height: Int = WRAP_CONTENT) =
        LinearLayout.LayoutParams(MATCH_PARENT, height).apply { topMargin = dp(12) }

    private fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(14).toFloat() }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(Palette.CARD)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun scroll(child: View) = ScrollView(this).apply {
        addView(child, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun button(value: String, fill: Int, color: Int, onClick: () -> Unit) = label(value, 18f, color).apply {
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), shape(fill), null)
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun field(hintText: String, type: Int) = EditText(this).apply {
        hint = hintText
        inputType = type
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        textSize = 20f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.MUTED)
        background = shape(Palette.TRACK)
        setPadding(dp(16), 0, dp(16), 0)
    }

    private fun stat(name: String, value: String, unit: String, color: Int, size: Float = 34f) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(name, 14f, Palette.MUTED))
        addView(label("$value $unit", size, color))
    }

    private fun row(vararg views: View, height: Int = WRAP_CONTENT, weights: FloatArray? = null) = LinearLayout(this).apply {
        isBaselineAligned = false
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, height, weights?.get(i) ?: 1f).apply { if (i > 0) marginStart = dp(12) })
        }
    }

    private companion object { const val NOISE_PERCENT = 10 }
}

fun isMlab(server: String) = server == "mlab" || server.startsWith("mlab:")

/** Accepts "mlab", "mlab:sin02", "192.168.1.10:8080" as well as a full URL. Returns null when it is not a server address. */
fun normalizeServer(text: String): String? {
    val t = text.trim().trimEnd('/')
    if (Regex("mlab(:[a-z]{3}\\d{2,})?", RegexOption.IGNORE_CASE).matches(t)) return t.lowercase()
    val url = if ("://" in t) t else "http://$t"
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return url.takeIf { (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrEmpty() }
}
