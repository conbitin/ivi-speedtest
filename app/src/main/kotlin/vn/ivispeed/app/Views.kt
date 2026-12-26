package vn.ivispeed.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import vn.ivispeed.core.Phase
import kotlin.math.ln
import kotlin.math.min

object Palette {
    const val BG = 0xFF0E1420.toInt()
    const val CARD = 0xFF1A2333.toInt()
    const val TEXT = 0xFFF2F5FA.toInt()
    const val MUTED = 0xFFA3B0C5.toInt()
    const val TRACK = 0xFF2A364B.toInt()
    const val DOWN = 0xFF35D0BA.toInt()
    const val UP = 0xFFB79CFF.toInt()
    const val PING = 0xFFFFC857.toInt()
    const val BAD = 0xFFFF8A80.toInt()
}

fun speedText(mbps: Double): String = when {
    mbps >= 100 -> "%.0f".format(mbps)
    mbps >= 10 -> "%.1f".format(mbps)
    else -> "%.2f".format(mbps)
}

/** Speed dial on a log scale, with a trace of the current phase underneath the number. */
class GaugeView(context: Context) : View(context) {
    var phase: Phase? = null
        set(v) { if (v != field) { trace.clear(); field = v }; invalidate() }
    var value = 0.0
    var caption = "Sẵn sàng"
    private val trace = ArrayList<Pair<Float, Double>>()

    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val box = RectF()
    private val path = Path()

    fun progress(p: Phase, fraction: Float, v: Double) {
        phase = p
        value = v
        if (p != Phase.LATENCY) trace += fraction to v
        invalidate()
    }

    private fun position(mbps: Double) = (ln(1 + mbps) / ln(1001.0)).coerceIn(0.0, 1.0).toFloat()

    override fun onDraw(canvas: Canvas) {
        val r = min(width / 2f, height / 1.75f) * 0.84f
        val cx = width / 2f
        val cy = height * 0.54f
        val color = when (phase) { Phase.UPLOAD -> Palette.UP; Phase.LATENCY -> Palette.PING; else -> Palette.DOWN }
        box.set(cx - r, cy - r, cx + r, cy + r)
        arc.strokeWidth = r * 0.1f
        arc.color = Palette.TRACK
        canvas.drawArc(box, START, SWEEP, false, arc)
        val speed = phase == Phase.DOWNLOAD || phase == Phase.UPLOAD
        if (speed && value > 0) {
            arc.color = color
            canvas.drawArc(box, START, SWEEP * position(value), false, arc)
        }

        text.color = Palette.MUTED
        text.textSize = r * 0.1f
        for (t in intArrayOf(0, 5, 20, 100, 300, 1000)) {
            val a = Math.toRadians((START + SWEEP * position(t.toDouble())).toDouble())
            canvas.drawText(
                "$t", cx + (r * 0.8 * Math.cos(a)).toFloat(),
                cy + (r * 0.8 * Math.sin(a)).toFloat() + r * 0.035f, text,
            )
        }

        text.color = Palette.TEXT
        text.textSize = r * 0.42f
        val shown = when {
            phase == null -> "–"
            speed -> speedText(value)
            else -> "%.0f".format(value)
        }
        canvas.drawText(shown, cx, cy + r * 0.08f, text)
        text.color = Palette.MUTED
        text.textSize = r * 0.13f
        canvas.drawText(if (phase == Phase.LATENCY) "ms" else "Mbps", cx, cy + r * 0.27f, text)
        text.color = if (phase == null) Palette.MUTED else color
        canvas.drawText(caption, cx, cy + r * 0.92f, text)

        if (trace.size > 1) {
            val top = trace.maxOf { it.second }.coerceAtLeast(0.01)
            path.rewind()
            trace.forEachIndexed { i, (f, v) ->
                val x = cx - r * 0.45f + r * 0.9f * f
                val y = cy + r * 0.68f - (v / top).toFloat() * r * 0.3f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            line.color = color
            line.strokeWidth = r * 0.02f
            canvas.drawPath(path, line)
        }
    }

    private companion object { const val START = 150f; const val SWEEP = 240f }
}

/** Two bars on one scale. */
class PairBars(context: Context, private val a: Double, private val b: Double) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val top = maxOf(a, b)
        val h = height * 0.4f
        listOf(a to Palette.DOWN, b to Palette.UP).forEachIndexed { i, (v, color) ->
            val y = i * height * 0.55f
            paint.color = Palette.TRACK
            canvas.drawRoundRect(0f, y, width.toFloat(), y + h, h / 2, h / 2, paint)
            if (top > 0 && v > 0) {
                paint.color = color
                canvas.drawRoundRect(0f, y, (width * v / top).toFloat().coerceAtLeast(h), y + h, h / 2, h / 2, paint)
            }
        }
    }
}
