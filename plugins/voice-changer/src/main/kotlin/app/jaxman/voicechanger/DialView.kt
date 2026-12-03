package app.jaxman.voicechanger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** The voice dial, drawn to match the design: outer ring with ticks, inner knob, blurple pointer. */
class DialView(context: Context, initial: Int, private val onPick: (Int) -> Unit) : View(context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    /** Index into PRESETS, or -1 when the sliders are set to something custom. */
    private var selected = initial

    private val outerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E1F25") }
    private val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A3C43"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val innerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2C2D32") }
    private val innerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55575E"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80848E"); strokeWidth = dp(2.5f); strokeCap = Paint.Cap.ROUND
    }
    private val tickOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = dp(4f); strokeCap = Paint.Cap.ROUND
    }
    private val pointer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5865F2"); strokeWidth = dp(5.5f); strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9A9CA3"); textSize = dp(14f); textAlign = Paint.Align.CENTER
    }
    private val labelOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(15.5f); textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var cx = 0f
    private var cy = 0f
    private var outerR = 0f
    private var innerR = 0f
    private var labelR = 0f

    fun select(index: Int) {
        if (index != selected) { selected = index; invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val size = minOf(w, dp(250f).toInt())
        setMeasuredDimension(w, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val s = min(w, h).toFloat()
        cx = w / 2f
        cy = h / 2f
        outerR = s * 0.34f
        innerR = s * 0.21f
        labelR = s * 0.44f
    }

    private fun px(angle: Float, r: Float) = cx + r * cos(Math.toRadians(angle.toDouble())).toFloat()
    private fun py(angle: Float, r: Float) = cy - r * sin(Math.toRadians(angle.toDouble())).toFloat()

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, outerR, outerFill)
        canvas.drawCircle(cx, cy, outerR, outerStroke)
        canvas.drawCircle(cx, cy, innerR, innerFill)
        canvas.drawCircle(cx, cy, innerR, innerStroke)

        PRESETS.forEachIndexed { i, stop ->
            val on = i == selected
            val r1 = if (on) outerR * 0.80f else outerR * 0.86f
            val r2 = outerR * 0.93f
            canvas.drawLine(px(stop.angle, r1), py(stop.angle, r1), px(stop.angle, r2), py(stop.angle, r2), if (on) tickOn else tick)

            val p = if (on) labelOn else label
            // Two-word labels go on two lines so they don't run off the edge.
            val lines = stop.label.split(' ')
            val lineH = p.fontSpacing
            val tx = px(stop.angle, labelR)
            val top = py(stop.angle, labelR) - (p.descent() + p.ascent()) / 2 - lineH * (lines.size - 1) / 2
            lines.forEachIndexed { n, line -> canvas.drawText(line, tx, top + n * lineH, p) }
        }

        if (selected < 0) return
        val a = PRESETS[selected].angle
        canvas.drawLine(px(a, innerR * 0.32f), py(a, innerR * 0.32f), px(a, innerR * 0.72f), py(a, innerR * 0.72f), pointer)
    }

    private fun nearest(angle: Float): Int {
        var best = 0
        var bestDist = Float.MAX_VALUE
        PRESETS.forEachIndexed { i, stop ->
            var d = abs(angle - stop.angle) % 360f
            if (d > 180f) d = 360f - d
            if (d < bestDist) { bestDist = d; best = i }
        }
        return best
    }

    private fun pick(i: Int) {
        if (i == selected) return
        selected = i
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        onPick(i)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - cx
        val dy = cy - event.y
        val dist = hypot(dx, dy)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN && dist > labelR * 1.25f) return false
                if (dist < innerR * 0.15f) return true
                val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                pick(nearest(angle))
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_UP -> { performClick(); return true }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
