package app.jaxman.voicechanger

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs

/** Floating voice button shown during calls, and the dial sheet it opens. */
object VoicePanel {
    private const val PREFS = "jaxman.voicechanger"
    private var activityRef: WeakReference<Activity>? = null
    private var button: View? = null
    private var dialog: Dialog? = null
    private var inCall = false

    var effect: Int = 0
        private set

    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
        effect = activity.getSharedPreferences(PREFS, 0).getInt("effect", 0)
        Native.setEffectSafe(effect)
        if (inCall) activity.runOnUiThread { showButton() }
    }

    fun setInCall(value: Boolean) {
        inCall = value
        val act = activityRef?.get() ?: return
        act.runOnUiThread { if (value) showButton() else hideButton() }
    }

    private fun choose(stop: Stop, title: TextView?) {
        effect = stop.effect
        Native.setEffectSafe(effect)
        activityRef?.get()?.getSharedPreferences(PREFS, 0)?.edit()?.putInt("effect", effect)?.apply()
        title?.text = titleFor(effect)
        updateButton()
    }

    private fun titleFor(effect: Int): String {
        val stop = STOPS.firstOrNull { it.effect == effect } ?: STOPS[0]
        return if (stop.effect == 0) "Off (your normal voice)" else stop.label
    }

    private fun dp(act: Activity, v: Float) = (v * act.resources.displayMetrics.density).toInt()

    private fun updateButton() {
        val b = button as? TextView ?: return
        val bg = b.background as? GradientDrawable ?: return
        bg.setColor(Color.parseColor(if (effect == 0) "#2B2D31" else "#5865F2"))
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun showButton() {
        val act = activityRef?.get() ?: return
        if (act.isFinishing) return
        if (button?.parent != null) return
        val root = act.window?.decorView as? ViewGroup ?: return
        val size = dp(act, 52f)

        val b = TextView(act).apply {
            text = "🎙"
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (effect == 0) "#2B2D31" else "#5865F2"))
                setStroke(dp(act, 1.5f), Color.parseColor("#4E5058"))
            }
            elevation = dp(act, 8f).toFloat()
            contentDescription = "Voice changer"
        }
        val lp = FrameLayout.LayoutParams(size, size, Gravity.START or Gravity.TOP).apply {
            leftMargin = dp(act, 14f)
            topMargin = (act.resources.displayMetrics.heightPixels * 0.42f).toInt()
        }

        // Tap opens the dial, drag moves the button up and down, long press shows debug info.
        var downY = 0f
        var startTop = 0
        var moved = false
        b.setOnTouchListener { v, e ->
            val p = v.layoutParams as FrameLayout.LayoutParams
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; startTop = p.topMargin; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (abs(dy) > dp(act, 6f)) moved = true
                    if (moved) {
                        p.topMargin = (startTop + dy).toInt().coerceIn(dp(act, 40f), root.height - size - dp(act, 40f))
                        v.layoutParams = p
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (e.eventTime - e.downTime > 600) showDebug(act) else openDial(act)
                }
            }
            true
        }
        root.addView(b, lp)
        button = b
    }

    private fun hideButton() {
        button?.let { (it.parent as? ViewGroup)?.removeView(it) }
        button = null
        dialog?.dismiss()
        dialog = null
    }

    private fun showDebug(act: Activity) {
        android.app.AlertDialog.Builder(act)
            .setTitle("Voice Changer debug")
            .setMessage(Native.statusSafe())
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    @SuppressLint("SetTextI18n")
    fun openDial(act: Activity) {
        if (dialog?.isShowing == true) return
        val pad = dp(act, 20f)
        val title = TextView(act).apply {
            text = titleFor(effect)
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(act).apply {
            text = "Turn the dial, or tap a name"
            textSize = 15f
            setTextColor(Color.parseColor("#9A9CA3"))
            gravity = Gravity.CENTER
            setPadding(0, dp(act, 6f), 0, dp(act, 8f))
        }
        val dial = DialView(act, effect) { stop -> choose(stop, title) }

        val content = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(act, 28f), pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E1015"))
                cornerRadius = dp(act, 24f).toFloat()
            }
            addView(title)
            addView(subtitle)
            addView(dial, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val d = Dialog(act).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { dialog = null }
        }
        dialog = d
        d.show()
        d.window?.setLayout((act.resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
