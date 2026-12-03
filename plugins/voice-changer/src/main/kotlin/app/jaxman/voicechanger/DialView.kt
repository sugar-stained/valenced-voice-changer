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

/**
 * The voice dial: outer ring with ticks, inner knob, blurple pointer.
 * [stops] are (index into PRESETS, angle) pairs; 0 degrees = right, 90 = up.
 * The knob in the middle is a button ([centerLabel], e.g. "More" or "Back").
 */
class DialView(
    context: Context,
    private val stops: List<Pair<Int, Float>>,
    initial: Int,
    private val centerLabel: String,
    private val big: Boolean,
    private val onPick: (Int) -> Unit,
    private val onCenter: () -> Unit,
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    /** Index into PRESETS of the selected voice; ignored if it isn't on this dial. */
    private var selected = initial
    /** Light up the knob (used when the active voice lives on the other dial). */
    var knobLit = false
        set(value) { field = value; invalidate() }

    private val blurple = Color.parseColor("#5865F2")
    private val outerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E1F25") }
    private val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A3C43"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val innerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2C2D32") }
    private val innerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f) }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80848E"); strokeWidth = dp(2.5f); strokeCap = Paint.Cap.ROUND
    }
    private val tickOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = dp(4f); strokeCap = Paint.Cap.ROUND
    }
    private val pointer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = blurple; strokeWidth = dp(5f); strokeCap = Paint.Cap.ROUND
    }
    private val labelSize = if (big) 15f else 13.5f
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9A9CA3"); textSize = dp(labelSize); textAlign = Paint.Align.CENTER
    }
    private val labelOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(labelSize + 1.5f); textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val center = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(if (big) 15f else 13f); textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var cx = 0f
    private var cy = 0f
    private var outerR = 0f
    private var innerR = 0f
    private var labelR = 0f
    private var centerDown = false

    fun select(index: Int) {
        if (index != selected) { selected = index; invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val size = minOf(w, dp(if (big) 330f else 240f).toInt())
        setMeasuredDimension(w, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val s = min(w, h).toFloat()
        cx = w / 2f
        cy = h / 2f
        outerR = s * 0.31f
        innerR = s * 0.19f
        labelR = s * 0.40f
    }

    private fun px(angle: Float, r: Float) = cx + r * cos(Math.toRadians(angle.toDouble())).toFloat()
    private fun py(angle: Float, r: Float) = cy - r * sin(Math.toRadians(angle.toDouble())).toFloat()

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, outerR, outerFill)
        canvas.drawCircle(cx, cy, outerR, outerStroke)
        innerStroke.color = if (knobLit) blurple else Color.parseColor("#55575E")
        canvas.drawCircle(cx, cy, innerR, innerFill)
        canvas.drawCircle(cx, cy, innerR, innerStroke)

        stops.forEach { (index, angle) ->
            val on = index == selected
            val r1 = if (on) outerR * 0.80f else outerR * 0.86f
            val r2 = outerR * 0.93f
            canvas.drawLine(px(angle, r1), py(angle, r1), px(angle, r2), py(angle, r2), if (on) tickOn else tick)

            // Labels: two-word names on two lines, pushed out by their own width so they never touch the ring.
            val p = if (on) labelOn else label
            val lines = PRESETS[index].label.split(' ')
            val halfW = lines.maxOf { p.measureText(it) } / 2
            val lineH = p.fontSpacing
            val rad = Math.toRadians(angle.toDouble())
            val r = labelR + halfW * abs(cos(rad)).toFloat() + lineH * lines.size / 2 * abs(sin(rad)).toFloat() * 0.6f
            val tx = px(angle, r).coerceIn(halfW + dp(2f), width - halfW - dp(2f))
            val top = py(angle, r) - (p.descent() + p.ascent()) / 2 - lineH * (lines.size - 1) / 2
            lines.forEachIndexed { n, line -> canvas.drawText(line, tx, top + n * lineH, p) }
        }

        canvas.drawText(centerLabel, cx, cy - (center.descent() + center.ascent()) / 2, center)

        val sel = stops.firstOrNull { it.first == selected } ?: return
        val a = sel.second
        canvas.drawLine(px(a, innerR * 0.60f), py(a, innerR * 0.60f), px(a, innerR * 0.88f), py(a, innerR * 0.88f), pointer)
    }

    private fun nearest(angle: Float): Int {
        var best = stops[0].first
        var bestDist = Float.MAX_VALUE
        stops.forEach { (index, a) ->
            var d = abs(angle - a) % 360f
            if (d > 180f) d = 360f - d
            if (d < bestDist) { bestDist = d; best = index }
        }
        return best
    }

    private fun pick(index: Int) {
        if (index == selected) return
        selected = index
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        onPick(index)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - cx
        val dy = cy - event.y
        val dist = hypot(dx, dy)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (dist > labelR * 1.6f) return false
                centerDown = dist < innerR * 0.9f
                if (centerDown) return true
                pick(nearest(Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()))
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (centerDown) return true
                if (dist < innerR * 0.5f) return true
                pick(nearest(Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()))
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (centerDown && dist < innerR) { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onCenter() }
                centerDown = false
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> centerDown = false
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
