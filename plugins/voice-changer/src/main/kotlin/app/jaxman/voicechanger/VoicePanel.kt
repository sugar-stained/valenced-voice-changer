package app.jaxman.voicechanger

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** The voice button (docked to Discord's call bar when it can find it) and the voice sheet. */
object VoicePanel {
    private var activityRef: WeakReference<Activity>? = null
    private var button: VoiceIcon? = null
    private var dialog: Dialog? = null
    private var inCall = false
    private var preDraw: ViewTreeObserver.OnPreDrawListener? = null

    // Slide/fade animation state
    private var shown = false
    private var slide = 0f          // extra x offset while sliding in/out
    private var anim: android.animation.ValueAnimator? = null
    private var lastX = 0f

    // Call bar tracking
    private var barRef: WeakReference<View>? = null
    private var lastSearch = 0L
    /** True once Discord's call bar has our real button; the floating one is then only a backup. */
    @Volatile private var nativeButton = false

    fun setNativeButton(on: Boolean) {
        nativeButton = on
        val act = activityRef?.get() ?: return
        act.runOnUiThread { if (on) hideButton() else if (inCall) showButton() }
    }

    fun openFromJs() {
        val act = activityRef?.get() ?: return
        act.runOnUiThread { openSheet(act) }
    }
    var lastLabels: String = "not searched"
        private set

    private val BLURPLE = Color.parseColor("#5865F2")
    private val HANGUP = Regex("(?i)(disconnect|leave|hang ?up|end call|end the call)")

    var state = VoiceState()
        private set
    val settings get() = state.toSettings()

    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
        state = VoiceState.load(activity)
        Native.apply(settings)
        // AI Princess was removed: wipe its saved Fish key and voice ID from the phone.
        activity.getSharedPreferences("jaxman.voicechanger.ai", 0).edit().clear().apply()
        if (inCall) activity.runOnUiThread { showButton() }
    }

    val isInCall get() = inCall
    const val PICK_SONG = 0x7C51

    fun attachedActivity(): Activity? = activityRef?.get()

    fun toast(message: String) {
        val act = activityRef?.get() ?: return
        act.runOnUiThread { android.widget.Toast.makeText(act, message, android.widget.Toast.LENGTH_LONG).show() }
    }

    fun setInCall(value: Boolean) {
        inCall = value
        val act = activityRef?.get() ?: return
        if (!value) { Monitor.setOn(act, false); MusicPlayer.stop() }
        act.runOnUiThread { if (value) showButton() else hideButton() }
    }

    private fun update(new: VoiceState) {
        state = new
        Native.apply(new.toSettings())
        activityRef?.get()?.let { new.save(it) }
        button?.active = !new.toSettings().isOff
    }

    private fun dp(act: Activity, v: Float) = (v * act.resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ button

    @SuppressLint("ClickableViewAccessibility")
    private fun showButton() {
        val act = activityRef?.get() ?: return
        if (act.isFinishing || button?.parent != null || nativeButton) return
        val root = act.window?.decorView as? ViewGroup ?: return
        val size = dp(act, 50f)

        val b = VoiceIcon(act).apply {
            active = !settings.isOff
            elevation = dp(act, 6f).toFloat()
            contentDescription = "Voice changer"
        }
        b.visibility = View.INVISIBLE
        b.alpha = 0f
        shown = false
        root.addView(b, FrameLayout.LayoutParams(size, size, Gravity.START or Gravity.TOP))
        button = b

        // Tap opens the sheet, long press shows debug info, drag moves it (only while floating).
        var downY = 0f
        var moved = false
        b.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (abs(dy) > dp(act, 6f)) moved = true
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (e.eventTime - e.downTime > 600) showDebug(act) else openSheet(act)
                }
            }
            true
        }

        // Follow the call bar every frame, since it can move and resize.
        val listener = ViewTreeObserver.OnPreDrawListener {
            button?.let { position(act, it) }
            true
        }
        root.viewTreeObserver.addOnPreDrawListener(listener)
        preDraw = listener
        position(act, b)
    }

    private fun hideButton() {
        val b = button
        if (b != null) {
            preDraw?.let { (b.parent as? View)?.viewTreeObserver?.removeOnPreDrawListener(it) }
            (b.parent as? ViewGroup)?.removeView(b)
        }
        preDraw = null
        anim?.cancel()
        anim = null
        shown = false
        button = null
        barRef = null
        dialog?.dismiss()
        dialog = null
    }

    private fun currentBar(): View? = barRef?.get()?.takeIf { it.isAttachedToWindow && fullyVisible(it) }

    private val visibleRect = android.graphics.Rect()

    /**
     * True only when the whole view is on screen and not faded out. When you leave the call screen,
     * Discord slides the call sheet down off the screen instead of removing it.
     */
    private fun fullyVisible(v: View): Boolean {
        if (!v.isShown || v.height <= 0 || v.width <= 0) return false
        if (!v.getGlobalVisibleRect(visibleRect)) return false
        if (visibleRect.height() < v.height - 2 || visibleRect.width() < v.width * 0.9f) return false
        var alpha = 1f
        var p: View? = v
        while (p != null) {
            alpha *= p.alpha
            p = p.parent as? View
        }
        return alpha > 0.6f
    }

    private fun position(act: Activity, b: View) {
        var bar = currentBar()
        val now = SystemClock.uptimeMillis()
        if (bar == null && now - lastSearch > 500) {
            lastSearch = now
            bar = findCallBar(act)
            barRef = bar?.let { WeakReference(it) }
        }
        val root = b.parent as? View ?: return
        // Only show the button while Discord's call controls bar is on screen.
        if (bar == null) {
            if (shown) animateOut(b)
            return
        }
        val rootLoc = IntArray(2).also { root.getLocationOnScreen(it) }
        val loc = IntArray(2).also { bar.getLocationOnScreen(it) }
        val x = (loc[0] - rootLoc[0]).toFloat()
        val y = (loc[1] - rootLoc[1] - b.height - dp(act, 26f)).toFloat()
        lastX = x
        if (!shown) animateIn(b, x)
        val tx = x + slide
        if (b.translationX != tx) b.translationX = tx
        if (b.translationY != y) b.translationY = y
        (b as? VoiceIcon)?.let { if (it.round) it.round = false }
    }

    /** Slides out from the left edge of the screen while fading in. */
    private fun animateIn(b: View, x: Float) {
        shown = true
        anim?.cancel()
        b.visibility = View.VISIBLE
        val start = -(x + b.width.coerceAtLeast(1))
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                slide = start * (1f - t)
                b.alpha = t
                b.translationX = lastX + slide
            }
            start()
        }
    }

    /** Slides back to the left edge while fading out. */
    private fun animateOut(b: View) {
        shown = false
        anim?.cancel()
        val end = -(lastX + b.width.coerceAtLeast(1))
        val from = slide
        val fromAlpha = b.alpha
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = android.view.animation.AccelerateInterpolator(1.4f)
            addUpdateListener {
                val t = it.animatedValue as Float
                slide = from + (end - from) * t
                b.alpha = fromAlpha * (1f - t)
                b.translationX = lastX + slide
                if (t >= 1f) b.visibility = View.INVISIBLE
            }
            start()
        }
    }

    /** Finds the row holding Discord's hang-up button, by its accessibility label. */
    private fun findCallBar(act: Activity): View? {
        val root = act.window?.decorView ?: return null
        val labels = mutableListOf<String>()
        var best: View? = null
        var bestY = -1
        fun walk(v: View, depth: Int) {
            if (depth > 60 || v === button) return
            val desc = v.contentDescription?.toString()
            if (!desc.isNullOrBlank() && v.isShown) {
                val loc = IntArray(2).also { v.getLocationOnScreen(it) }
                if (loc[1] > root.height / 2) labels += desc
                if (HANGUP.containsMatchIn(desc) && loc[1] > bestY && isCallRow(v, root.width)) {
                    best = v; bestY = loc[1]
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        lastLabels = labels.distinct().take(15).joinToString(" | ").ifEmpty { "none" }
        return best?.parent as? View
    }

    /**
     * The call controls row is wide, holds 4+ buttons (camera, mic, share, soundboard, hang up),
     * and the hang-up button is the rightmost of them.
     */
    private fun isCallRow(hangup: View, screenWidth: Int): Boolean {
        val row = hangup.parent as? ViewGroup ?: return false
        if (!fullyVisible(row) || row.width < screenWidth * 0.6f) return false
        val shown = (0 until row.childCount).map { row.getChildAt(it) }.filter { it.isShown && it.width > 0 }
        if (shown.size < 4) return false
        return shown.maxByOrNull { it.x + it.width } === hangup
    }

    private fun describe(row: View?): String {
        val g = row as? ViewGroup ?: return "none"
        val loc = IntArray(2).also { g.getLocationOnScreen(it) }
        val kids = (0 until g.childCount).map { g.getChildAt(it) }.filter { it.isShown }
            .joinToString(", ") { it.contentDescription?.toString() ?: it.javaClass.simpleName }
        return "${g.width}x${g.height} at y=${loc[1]} [$kids]"
    }

    private fun showDebug(act: Activity) {
        val text = "Real call bar button: " + (if (nativeButton) "yes" else "no") + "\n\n" + Native.statusSafe() +
            "\nCall bar: " + describe(currentBar())
        val body = TextView(act).apply {
            this.text = text
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(dp(act, 20f), dp(act, 10f), dp(act, 20f), 0)
        }
        android.app.AlertDialog.Builder(act)
            .setTitle("Voice Changer debug")
            .setView(ScrollView(act).apply { addView(body) })
            .setPositiveButton("Copy") { _, _ ->
                val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Voice Changer report", text))
                toast("Report copied. Paste it to Claude.")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ------------------------------------------------------------------ sheet

    private fun titleFor(s: VoiceState): String =
        if (s.preset == 0) (if (s.hasExtras) "Normal voice" else "Off (your normal voice)") else s.base.label

    private fun subtitleFor(s: VoiceState): String =
        if (s.hasExtras) "+ " + s.extrasText() else "Turn the dial, or tap a name"

    /** "Play into call" and "My presets", shown on the More page. [onChange] refreshes the open panels. */
    @SuppressLint("SetTextI18n")
    private fun buildExtras(act: Activity, onChange: () -> Unit): List<View> {
        val muted = Color.parseColor("#9A9CA3")
        lateinit var rebuildChipsRef: () -> Unit
        fun changed() { onChange(); rebuildChipsRef() }
        // ---- My presets: saved combos as chips. Tap to use, hold to delete.
        val customs = CustomPresets.load(act)
        val chipRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var rebuildChips: () -> Unit

        fun chip(label: String, on: Boolean, dashed: Boolean = false) = TextView(act).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(act, 12f), dp(act, 7f), dp(act, 12f), dp(act, 7f))
            background = GradientDrawable().apply {
                cornerRadius = dp(act, 16f).toFloat()
                setColor(if (on) BLURPLE else Color.parseColor("#24262C"))
                if (dashed) setStroke(dp(act, 1f), Color.parseColor("#4E5058"), dp(act, 4f).toFloat(), dp(act, 3f).toFloat())
            }
        }

        fun saveCurrent() {
            if (customs.size >= CustomPresets.MAX) {
                toast("You can save up to ${CustomPresets.MAX} presets. Hold one to delete it.")
                return
            }
            val input = android.widget.EditText(act).apply {
                hint = "Name"
                setSingleLine()
                filters = arrayOf(android.text.InputFilter.LengthFilter(16))
            }
            val box = FrameLayout(act).apply {
                setPadding(dp(act, 20f), dp(act, 8f), dp(act, 20f), 0)
                addView(input)
            }
            android.app.AlertDialog.Builder(act)
                .setTitle("Save this voice")
                .setView(box)
                .setPositiveButton("Save") { _, _ ->
                    val name = input.text.toString().trim().ifEmpty { "Preset ${customs.size + 1}" }
                    customs.removeAll { it.name.equals(name, ignoreCase = true) }
                    customs += CustomPreset(name, state)
                    CustomPresets.save(act, customs)
                    rebuildChips()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        fun importCode() {
            val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(act)?.toString() }.getOrNull() ?: ""
            val input = android.widget.EditText(act).apply {
                hint = "Paste a VC1. code"
                setSingleLine()
                if (ShareCode.decode(clip) != null) setText(clip.trim())
            }
            val box = FrameLayout(act).apply {
                setPadding(dp(act, 20f), dp(act, 8f), dp(act, 20f), 0)
                addView(input)
            }
            android.app.AlertDialog.Builder(act)
                .setTitle("Import a voice")
                .setView(box)
                .setPositiveButton("Import") { _, _ ->
                    val p = ShareCode.decode(input.text.toString())
                    when {
                        p == null -> toast("That's not a voice code. It should start with VC1.")
                        customs.size >= CustomPresets.MAX && customs.none { it.name.equals(p.name, true) } ->
                            toast("You can save up to ${CustomPresets.MAX} presets. Hold one to delete it.")
                        else -> {
                            customs.removeAll { it.name.equals(p.name, ignoreCase = true) }
                            customs += p
                            CustomPresets.save(act, customs)
                            update(p.state); changed()
                            toast("Imported \"${p.name}\"")
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        rebuildChips = {
            chipRow.removeAllViews()
            val gap = dp(act, 8f)
            customs.forEach { c ->
                val v = chip(c.name, CustomPresets.same(c.state, state))
                v.setOnClickListener { update(c.state); changed() }
                v.setOnLongClickListener {
                    android.app.AlertDialog.Builder(act)
                        .setTitle(c.name)
                        .setItems(arrayOf("Share code", "Delete")) { _, which ->
                            if (which == 0) {
                                val code = ShareCode.encode(c)
                                val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("Voice code", code))
                                toast("Code copied. Paste it in chat so friends can import \"${c.name}\".")
                            } else {
                                customs.remove(c)
                                CustomPresets.save(act, customs)
                                rebuildChips()
                            }
                        }
                        .show()
                    true
                }
                chipRow.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = gap })
            }
            val add = chip("+ Save", false, dashed = true)
            add.setOnClickListener { saveCurrent() }
            chipRow.addView(add, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = gap })
            val imp = chip("Import", false, dashed = true)
            imp.setOnClickListener { importCode() }
            chipRow.addView(imp)
        }

        val myPresets = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(act, 12f), 0, 0)
            addView(TextView(act).apply {
                text = "My presets"
                textSize = 13f
                setTextColor(muted)
                setPadding(0, 0, 0, dp(act, 6f))
            })
            addView(android.widget.HorizontalScrollView(act).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipRow)
            })
        }

        fun pill(label: String, filled: Boolean, onClick: () -> Unit) = TextView(act).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, dp(act, 9f), 0, dp(act, 9f))
            background = GradientDrawable().apply {
                cornerRadius = dp(act, 10f).toFloat()
                setColor(if (filled) BLURPLE else Color.parseColor("#24262C"))
            }
            setOnClickListener { onClick() }
        }
        // One button: back to your normal voice with everything off.
        // ---- Play into call: a song from the phone, mixed into your mic.
        val songTitle = TextView(act).apply { textSize = 13f; setTextColor(Color.WHITE); setPadding(0, dp(act, 6f), 0, 0) }
        val songRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(act, 8f), 0, 0) }
        val pickBtn = pill("Pick a song", true) {
            val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "audio/*"
            }
            runCatching { act.startActivityForResult(i, PICK_SONG) }.onFailure { toast("Couldn't open the file picker") }
        }
        val pauseBtn = pill("Pause", false) { MusicPlayer.togglePause() }
        val stopBtn = pill("Stop", false) { MusicPlayer.stop() }
        songRow.addView(pickBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply { rightMargin = dp(act, 6f) })
        songRow.addView(pauseBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(act, 6f) })
        songRow.addView(stopBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val musicVolume = TextView(act).apply { textSize = 13f; setTextColor(Color.WHITE) }
        val musicBar = SeekBar(act).apply {
            max = 100
            progress = (MusicPlayer.volume * 100).roundToInt().coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(BLURPLE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#3A3C43"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    musicVolume.text = "Music volume  $p%"
                    if (fromUser) MusicPlayer.setVolume(p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        musicVolume.text = "Music volume  ${musicBar.progress}%"
        fun fmtTime(ms: Long) = "%d:%02d".format(ms / 60000, (ms / 1000) % 60)
        fun showMusic() {
            val st = MusicPlayer.state
            pauseBtn.text = if (st == MusicPlayer.State.Paused) "Resume" else "Pause"
            val active = st != MusicPlayer.State.Idle
            pauseBtn.alpha = if (active) 1f else 0.4f; pauseBtn.isEnabled = active
            stopBtn.alpha = if (active) 1f else 0.4f; stopBtn.isEnabled = active
            songTitle.text = when {
                MusicPlayer.error != null -> MusicPlayer.error
                active -> (if (st == MusicPlayer.State.Paused) "⏸ " else "♪ ") + MusicPlayer.title +
                    (if (MusicPlayer.durationMs > 0) "  ${fmtTime(MusicPlayer.positionMs)} / ${fmtTime(MusicPlayer.durationMs)}" else "")
                else -> "Everyone in the call hears it, mixed with your voice."
            }
            songTitle.setTextColor(if (MusicPlayer.error != null) Color.parseColor("#F23F43") else if (active) Color.WHITE else muted)
        }
        var lastUi = 0L
        MusicPlayer.onChange = {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastUi > 250 || MusicPlayer.state == MusicPlayer.State.Idle) {
                lastUi = now
                songTitle.post { showMusic() }
            }
        }
        showMusic()
        val music = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(act, 14f), 0, 0)
            addView(TextView(act).apply { text = "Play into call"; textSize = 13f; setTextColor(muted) })
            addView(songTitle)
            addView(songRow)
            addView(musicVolume, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(act, 10f) })
            addView(musicBar)
        }

        rebuildChipsRef = rebuildChips
        rebuildChips()
        return listOf(music, myPresets)
    }

    /** The bigger dial with the extra voices. [onChange] refreshes the main sheet. */
    private fun openMoreDial(act: Activity, onChange: () -> Unit) {
        val muted = Color.parseColor("#9A9CA3")
        val title = TextView(act).apply {
            textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            text = titleFor(state)
        }
        val subtitle = TextView(act).apply {
            text = "More voices, music and your presets"
            textSize = 13f; setTextColor(muted); gravity = Gravity.CENTER
            setPadding(0, dp(act, 3f), 0, dp(act, 6f))
        }
        lateinit var d: Dialog
        lateinit var big: DialView
        val refreshAll = {
            title.text = titleFor(state)
            big.select(state.preset)
            onChange()
        }
        big = DialView(act, MORE_DIAL, state.preset, "Back", big = true,
            onPick = { index -> update(state.copy(preset = index)); refreshAll() },
            onCenter = { d.dismiss() },
        )
        val extras = buildExtras(act) { refreshAll() }
        val column = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 12f), dp(act, 20f), dp(act, 12f), dp(act, 16f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E1015"))
                cornerRadius = dp(act, 22f).toFloat()
            }
            addView(title)
            addView(subtitle)
            addView(big, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            extras.forEach { addView(it) }
        }
        val scroll = ScrollView(act).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E1015"))
                cornerRadius = dp(act, 22f).toFloat()
            }
            addView(column)
        }
        column.background = null
        column.setPadding(dp(act, 18f), dp(act, 20f), dp(act, 18f), dp(act, 18f))
        d = Dialog(act).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(scroll)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { MusicPlayer.onChange = null }
        }
        d.show()
        d.window?.setLayout(minOf((act.resources.displayMetrics.widthPixels * 0.95f).toInt(), dp(act, 420f)), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    @SuppressLint("SetTextI18n", "UseSwitchCompatOrMaterialCode")
    fun openSheet(act: Activity) {
        if (dialog?.isShowing == true) return
        val pad = dp(act, 18f)
        val muted = Color.parseColor("#9A9CA3")

        val title = TextView(act).apply {
            textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(act).apply {
            textSize = 13f; setTextColor(muted); gravity = Gravity.CENTER
            setPadding(0, dp(act, 3f), 0, dp(act, 2f))
        }

        lateinit var dial: DialView
        val controls = mutableListOf<(VoiceState) -> Unit>() // refreshers for the sliders
        var syncing = false

        fun refresh(s: VoiceState) {
            syncing = true
            title.text = titleFor(s)
            subtitle.text = subtitleFor(s)
            dial.select(s.preset)
            dial.knobLit = s.preset != 0 && MAIN_DIAL.none { it.first == s.preset }
            controls.forEach { it(s) }
            syncing = false
        }

        dial = DialView(act, MAIN_DIAL, state.preset, "More", big = false,
            onPick = { index -> update(state.copy(preset = index)); refresh(state) },
            onCenter = { openMoreDial(act) { refresh(state) } },
        )

        fun slider(name: String, max: Int, toProgress: (VoiceState) -> Int, fmt: (Int) -> String,
                   apply: (VoiceState, Int) -> VoiceState): View {
            val value = TextView(act).apply { textSize = 13f; setTextColor(Color.WHITE) }
            val label = TextView(act).apply { text = name; textSize = 13f; setTextColor(muted) }
            val head = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(value)
            }
            val bar = SeekBar(act).apply {
                this.max = max
                progressTintList = ColorStateList.valueOf(BLURPLE)
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#3A3C43"))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                        value.text = fmt(p)
                        if (fromUser && !syncing) { update(apply(state, p)); refresh(state) }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) {}
                    override fun onStopTrackingTouch(sb: SeekBar) {}
                })
            }
            controls += { s -> bar.progress = toProgress(s); value.text = fmt(bar.progress) }
            return LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(act, 4f), 0, 0)
                addView(head)
                addView(bar)
            }
        }

        val pitch = slider("Pitch tweak", 48, { ((it.pitchTweak + 12f) * 2f).roundToInt() },
            { p -> val st = p / 2f - 12f; if (st == 0f) "0" else (if (st > 0) "+" else "") + "%.1f".format(st) },
            { s, p -> s.copy(pitchTweak = p / 2f - 12f) })
        // Voice size: right = sounds like a bigger person, left = smaller. Pitch stays the same.
        val formant = slider("Voice size", 80, { (40f - it.formantTweak).roundToInt() },
            { p -> val v = p - 40; when { v == 0 -> "normal"; v > 0 -> "bigger $v%"; else -> "smaller ${-v}%" } },
            { s, p -> s.copy(formantTweak = (40 - p).toFloat()) })
        val distortion = slider("Distortion", 100, { (it.distortion * 100).roundToInt() }, { "$it%" },
            { s, p -> s.copy(distortion = p / 100f) })
        val volume = slider("Volume", 40, { (it.volume * 20).roundToInt() }, { "${it * 5}%" },
            { s, p -> s.copy(volume = p / 20f) })

        val robot = Switch(act).apply {
            text = "Add robot"
            textSize = 13f
            setTextColor(muted)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(BLURPLE, Color.parseColor("#3A3C43")),
            )
            setPadding(0, dp(act, 6f), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                if (!syncing) { update(state.copy(robot = checked)); refresh(state) }
            }
        }
        val hear = Switch(act).apply {
            text = "Hear yourself (headphones)"
            textSize = 13f
            setTextColor(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(BLURPLE, Color.parseColor("#3A3C43")),
            )
            setPadding(0, dp(act, 6f), 0, 0)
            isChecked = Monitor.on
            setOnCheckedChangeListener { sw, checked ->
                if (!Monitor.setOn(act, checked)) {
                    sw.isChecked = false
                    toast("Plug in or connect headphones first, so your voice doesn't echo into the call.")
                }
            }
        }
        controls += { s ->
            robot.isChecked = s.robot || s.base.robot
            robot.isEnabled = !s.base.robot // the Robot preset already has it
        }

        fun pill(label: String, filled: Boolean, onClick: () -> Unit) = TextView(act).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, dp(act, 9f), 0, dp(act, 9f))
            background = GradientDrawable().apply {
                cornerRadius = dp(act, 10f).toFloat()
                setColor(if (filled) BLURPLE else Color.parseColor("#24262C"))
            }
            setOnClickListener { onClick() }
        }
        // One button: back to your normal voice with everything off.
        val buttons = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(act, 12f), 0, 0)
            addView(pill("Reset to normal voice", true) { update(VoiceState()); refresh(state) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        // Fine-tune: sliders and Add robot, folded away until you want them.
        val fine = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            addView(pitch)
            addView(formant)
            addView(distortion)
            addView(volume)
            addView(robot)
            visibility = if (state.hasExtras) View.VISIBLE else View.GONE
        }
        val fineHeader = TextView(act).apply {
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(act, 12f), 0, dp(act, 2f))
            fun label() { text = (if (fine.visibility == View.VISIBLE) "Fine-tune  ▾" else "Fine-tune  ▸") }
            label()
            setOnClickListener {
                fine.visibility = if (fine.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                label()
            }
        }

        val column = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(act, 18f), pad, dp(act, 16f))
            addView(title)
            addView(subtitle)
            addView(dial, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(hear)
            addView(fineHeader)
            addView(fine)
            addView(buttons)
        }
        val content = ScrollView(act).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E1015"))
                cornerRadius = dp(act, 20f).toFloat()
            }
            addView(column)
        }

        refresh(state)

        val d = Dialog(act).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { dialog = null; MusicPlayer.onChange = null }
        }
        dialog = d
        d.show()
        d.window?.setLayout(minOf((act.resources.displayMetrics.widthPixels * 0.84f).toInt(), dp(act, 340f)), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
