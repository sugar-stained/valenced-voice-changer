package app.jaxman.voicechanger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** The voice button: a rounded tile with a sound-wave icon, styled like Discord's call bar. */
class VoiceIcon(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private val tile = Paint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 3.2f * d }
    private val rect = RectF()

    var active = false
        set(value) { field = value; invalidate() }
    var round = false
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = if (round) w / 2 else 14 * d
        rect.set(border.strokeWidth, border.strokeWidth, w - border.strokeWidth, h - border.strokeWidth)
        tile.color = Color.parseColor(if (active) "#5865F2" else "#0B0D12")
        border.color = Color.parseColor(if (active) "#7984F5" else "#2E323A")
        canvas.drawRoundRect(rect, r, r, tile)
        canvas.drawRoundRect(rect, r, r, border)

        // Five bars, tallest in the middle: a "voice" wave.
        bar.color = Color.WHITE
        val heights = floatArrayOf(0.22f, 0.42f, 0.58f, 0.42f, 0.22f)
        val gap = w * 0.13f
        val startX = w / 2 - gap * 2
        for (i in heights.indices) {
            val x = startX + gap * i
            val half = h * heights[i] / 2
            canvas.drawLine(x, h / 2 - half, x, h / 2 + half, bar)
        }
    }
}
