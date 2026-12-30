package ca.silljer.lbzbalance

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import ca.silljer.lbzbalance.core.BalanceLog
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object Palette {
    val BG = 0xFF0D141C.toInt()
    val PANEL = 0xFF16212D.toInt()
    val LINE = 0xFF24323F.toInt()
    val INK = 0xFFE9EFF5.toInt()
    val DIM = 0xFF8A9BAB.toInt()
    val OK = 0xFF4FB3E8.toInt()
    val WARN = 0xFFF2B33D.toInt()
    val BAD = 0xFFFF5A4E.toInt()
    val ACCENT = 0xFFFF7A1A.toInt()
}

/** "+5.33" and "−0.73", with a true minus sign. */
fun signed(x: Double): String = String.format(Locale.US, "%+.2f", x).replace('-', '\u2212')

/**
 * The 8 cylinders laid out as they sit in the engine: odd cylinders on the driver side,
 * even on the passenger side, front at the top. Each tile has the value, a bar from -6 to +6
 * with marks at 2 and 4, and a trend line of recent readings.
 */
class EngineView(context: Context) : View(context) {
    private var history: List<BalanceLog.Row> = emptyList()

    /** Shows the last of [rows], with all of them as the trend. */
    fun show(rows: List<BalanceLog.Row>) {
        history = rows
        invalidate()
    }

    private val dp = resources.displayMetrics.density
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.PANEL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.DIM }
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.DIM; textAlign = Paint.Align.CENTER }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.RIGHT }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B1118.toInt() }
    private val tick = Paint().apply { color = 0xFF3A4A5A.toInt(); strokeWidth = 1f * dp }
    private val zero = Paint().apply { color = 0xFF7D8FA1.toInt(); strokeWidth = 2f * dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = Palette.DIM }
    private val mid = Paint().apply { color = 0xFF2B3A49.toInt(); strokeWidth = 1f * dp }
    private val dash = Paint().apply { color = Palette.LINE; strokeWidth = 2f * dp }
    private val rect = RectF()
    private val path = Path()

    private fun colorFor(x: Double): Int {
        val a = abs(x)
        return if (a >= 4) Palette.BAD else if (a >= 2) Palette.WARN else Palette.OK
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val gap = 8 * dp
        head.textSize = 13 * dp
        val headH = head.textSize * 3.2f
        canvas.drawText("Front of engine", w / 2, head.textSize, head)
        canvas.drawLine(0f, head.textSize * 1.5f, w, head.textSize * 1.5f, dash)
        val tileW = (w - gap) / 2
        canvas.drawText("Driver side", tileW / 2, headH - head.textSize * 0.5f, head)
        canvas.drawText("Passenger side", tileW + gap + tileW / 2, headH - head.textSize * 0.5f, head)
        val tileH = (h - headH - 3 * gap) / 4
        for (cyl in 1..8) {
            val col = if (cyl % 2 == 1) 0 else 1
            val row = (cyl - 1) / 2
            drawTile(canvas, cyl, col * (tileW + gap), headH + row * (tileH + gap), tileW, tileH)
        }
    }

    private fun drawTile(canvas: Canvas, cyl: Int, x: Float, y: Float, tw: Float, th: Float) {
        val v = history.lastOrNull()?.v?.getOrNull(cyl - 1)
        val c = if (v == null) Palette.INK else colorFor(v)
        val r = 12 * dp
        rect.set(x, y, x + tw, y + th)
        canvas.drawRoundRect(rect, r, r, panel)
        border.color = if (v != null && abs(v) >= 4) Palette.BAD else Palette.LINE
        canvas.drawRoundRect(rect, r, r, border)

        val pad = 10 * dp
        label.textSize = max(12 * dp, min(16 * dp, th * 0.14f))
        canvas.drawText("Cyl $cyl", x + pad, y + pad + label.textSize, label)

        big.textSize = max(18 * dp, min(th * 0.36f, tw * 0.19f))
        big.color = if (v == null || abs(v) < 2) Palette.INK else c
        canvas.drawText(if (v == null) "--" else signed(v), x + tw - pad, y + pad + big.textSize * 0.92f, big)

        // bar from -6 to +6
        val barY = y + th * 0.60f
        val barH = max(6 * dp, th * 0.07f)
        val left = x + pad
        val right = x + tw - pad
        val span = right - left
        rect.set(left, barY, right, barY + barH)
        canvas.drawRoundRect(rect, barH / 2, barH / 2, track)
        for (m in listOf(-4, -2, 2, 4)) {
            val mx = left + span * (m + 6) / 12f
            canvas.drawLine(mx, barY - 3 * dp, mx, barY + barH + 3 * dp, tick)
        }
        val cx = left + span / 2
        if (v != null) {
            val vx = left + span * ((max(-6.0, min(6.0, v)) + 6) / 12.0).toFloat()
            fill.color = c
            rect.set(min(cx, vx), barY, max(cx, vx), barY + barH)
            canvas.drawRoundRect(rect, barH / 2, barH / 2, fill)
        }
        canvas.drawLine(cx, barY - 4 * dp, cx, barY + barH + 4 * dp, zero)

        // trend line, -7 to +7 over the strip under the bar
        val top = barY + barH + 6 * dp
        val bottom = y + th - pad * 0.6f
        if (bottom - top > 8 * dp) {
            val midY = (top + bottom) / 2
            val half = (bottom - top) / 2
            canvas.drawLine(left, midY, right, midY, mid)
            if (history.size >= 2) {
                path.reset()
                history.forEachIndexed { k, row ->
                    val px = left + span * k / (history.size - 1)
                    val py = midY - (max(-7.0, min(7.0, row.v[cyl - 1])) / 7.0).toFloat() * half
                    // No line across a break in reading: nobody saw what happened in between.
                    if (k == 0 || row.startsRun) path.moveTo(px, py) else path.lineTo(px, py)
                }
                canvas.drawPath(path, spark)
            }
        }
    }
}
