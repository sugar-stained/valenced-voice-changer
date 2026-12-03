package app.jaxman.voicechanger

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * Holds the voice settings and does what the Discord-component sheet (JS side) asks.
 * There is no Android UI here anymore: every screen is drawn by Discord's own components.
 */
object VoicePanel {
    const val PICK_SONG = 0x7C51
    private var activityRef: WeakReference<Activity>? = null
    private var inCall = false

    var state = VoiceState()
        private set
    val settings get() = state.toSettings()
    val isInCall get() = inCall

    fun attachedActivity(): Activity? = activityRef?.get()

    fun attach(activity: Activity) {
        activityRef = WeakReference(activity)
        state = VoiceState.load(activity)
        Native.apply(settings)
        // AI Princess was removed: wipe its saved Fish key and voice ID from the phone.
        activity.getSharedPreferences("jaxman.voicechanger.ai", 0).edit().clear().apply()
    }

    fun setInCall(value: Boolean) {
        inCall = value
        val act = activityRef?.get() ?: return
        if (!value) { Monitor.setOn(act, false); MusicPlayer.stop() }
    }

    fun toast(message: String) {
        val act = activityRef?.get() ?: return
        act.runOnUiThread { Toast.makeText(act, message, Toast.LENGTH_LONG).show() }
    }

    fun update(new: VoiceState) {
        state = new
        Native.apply(new.toSettings())
        activityRef?.get()?.let { new.save(it) }
    }

    fun pickSong(): Boolean {
        val act = activityRef?.get() ?: return false
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        return runCatching { act.runOnUiThread { act.startActivityForResult(i, PICK_SONG) } }.isSuccess
    }
}
