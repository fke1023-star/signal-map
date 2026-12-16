package app.signalmap

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Last 60 s of the 250 ms user-plane probe: green bars = latency (log scale up to 1.2 s),
 * red = no answer (gap), purple lines = mode / cell changes.
 */
class LatencyGraph(context: Context) : View(context) {
    private var samples: List<Sample> = emptyList()
    private var marks: List<GraphMark> = emptyList()
    private val dp = resources.displayMetrics.density
    private val ok = Paint().apply { color = Color.rgb(0x1a, 0x98, 0x50) }
    private val bad = Paint().apply { color = Color.rgb(0xd7, 0x30, 0x27) }
    private val markP = Paint().apply { color = Color.rgb(0x7B, 0x3F, 0xE4); strokeWidth = 1.5f * dp }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x7B, 0x3F, 0xE4); textSize = 10 * dp }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY; textSize = 9 * dp }
    private val grid = Paint().apply { color = Color.argb(60, 128, 128, 128); strokeWidth = 1f }

    fun setData(s: List<Sample>, m: List<GraphMark>) {
        samples = s; marks = m; invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (140 * dp).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val top = 14 * dp; val bottom = h - 12 * dp
        val now = System.currentTimeMillis()
        val span = 60_000f
        fun x(t: Long) = w * (1f - (now - t) / span)
        fun y(ms: Int): Float {
            val v = ln(max(ms, 10).toFloat()) ; val lo = ln(10f); val hi = ln(1200f)
            return bottom - (bottom - top) * min(1f, (v - lo) / (hi - lo))
        }
        for (ms in intArrayOf(50, 200, 1000)) {
            val yy = y(ms); c.drawLine(0f, yy, w, yy, grid); c.drawText("$ms ms", 2 * dp, yy - 2 * dp, axis)
        }
        c.drawText("-60 s", 2 * dp, h - 1 * dp, axis)
        c.drawText("now", w - 22 * dp, h - 1 * dp, axis)
        val bw = max(2f, w / 240f)
        for (s in samples) {
            if (now - s.t > span) continue
            val xx = x(s.t)
            if (s.ok) c.drawRect(xx - bw / 2, y(s.ms), xx + bw / 2, bottom, ok)
            else c.drawRect(xx - bw / 2, top, xx + bw / 2, bottom, bad)
        }
        var lastLabelX = -1000f
        for (m in marks) {
            if (now - m.t > span) continue
            val xx = x(m.t)
            c.drawLine(xx, top, xx, bottom, markP)
            if (xx - lastLabelX > 60 * dp) {
                c.drawText(m.label, min(xx + 2 * dp, w - text.measureText(m.label)), top - 3 * dp, text)
                lastLabelX = xx
            }
        }
        if (samples.isNotEmpty()) postInvalidateDelayed(250)
    }
}
