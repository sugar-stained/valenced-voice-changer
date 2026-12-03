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

/** One stop on the dial: the native effect id, its label, and its angle (0 = right, 90 = up). */
data class Stop(val effect: Int, val label: String, val angle: Float)

val STOPS = listOf(
    Stop(0, "Off", 225f),
    Stop(2, "Girl", 180f),
    Stop(3, "Deep", 135f),
    Stop(1, "Robot", 90f),
    Stop(4, "Baby", 45f),
    Stop(5, "Mommy", 0f),
    Stop(6, "BAD", -45f),
)

/** The voice dial, drawn to match the design: outer ring with ticks, inner knob, blurple pointer. */
class DialView(context: Context, initialEffect: Int, private val onPick: (Stop) -> Unit) : View(context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var selected = STOPS.indexOfFirst { it.effect == initialEffect }.coerceAtLeast(0)

    private val outerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E1F25") }
    private val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A3C43"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val innerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2C2D32") }
    private val innerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55575E"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80848E"); strokeWidth = dp(3f); strokeCap = Paint.Cap.ROUND
    }
    private val tickOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = dp(5f); strokeCap = Paint.Cap.ROUND
    }
    private val pointer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5865F2"); strokeWidth = dp(7f); strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9A9CA3"); textSize = dp(17f); textAlign = Paint.Align.CENTER
    }
    private val labelOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(19f); textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var cx = 0f
    private var cy = 0f
    private var outerR = 0f
    private var innerR = 0f
    private var labelR = 0f

    fun select(effect: Int) {
        val i = STOPS.indexOfFirst { it.effect == effect }
        if (i >= 0) { selected = i; invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w)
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

        STOPS.forEachIndexed { i, stop ->
            val on = i == selected
            val r1 = if (on) outerR * 0.80f else outerR * 0.86f
            val r2 = outerR * 0.93f
            canvas.drawLine(px(stop.angle, r1), py(stop.angle, r1), px(stop.angle, r2), py(stop.angle, r2), if (on) tickOn else tick)

            val p = if (on) labelOn else label
            val tx = px(stop.angle, labelR)
            val ty = py(stop.angle, labelR) - (p.descent() + p.ascent()) / 2
            canvas.drawText(stop.label, tx, ty, p)
        }

        val a = STOPS[selected].angle
        canvas.drawLine(px(a, innerR * 0.32f), py(a, innerR * 0.32f), px(a, innerR * 0.72f), py(a, innerR * 0.72f), pointer)
    }

    private fun nearest(angle: Float): Int {
        var best = 0
        var bestDist = Float.MAX_VALUE
        STOPS.forEachIndexed { i, stop ->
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
        onPick(STOPS[i])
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
