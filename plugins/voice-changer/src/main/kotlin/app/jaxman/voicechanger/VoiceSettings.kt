package app.jaxman.voicechanger

import android.content.Context
import kotlin.math.abs

/** What the native effect gets. Pitch in semitones, distortion 0..1, volume 0..2. */
data class VoiceSettings(
    val pitch: Float = 0f,
    val distortion: Float = 0f,
    val volume: Float = 1f,
    val robot: Boolean = false,
) {
    val isOff get() = abs(pitch) < 0.01f && distortion < 0.005f && abs(volume - 1f) < 0.005f && !robot
}

/** A dial stop: a base voice at an angle (0 = right, 90 = up). */
data class Preset(val label: String, val angle: Float, val pitch: Float = 0f, val robot: Boolean = false)

val PRESETS = listOf(
    Preset("Off", 225f),
    Preset("Deep", 135f, pitch = -5f),
    Preset("Robot", 45f, robot = true),
    Preset("Baby", -45f, pitch = 9.5f),
)

/**
 * What the user picked: a base preset plus extras layered on top of it.
 * Switching presets keeps the extras.
 */
data class VoiceState(
    val preset: Int = 0,
    val pitchTweak: Float = 0f,
    val distortion: Float = 0f,
    val volume: Float = 1f,
    val robot: Boolean = false,
) {
    val base get() = PRESETS[preset.coerceIn(0, PRESETS.size - 1)]

    fun toSettings() = VoiceSettings(
        pitch = (base.pitch + pitchTweak).coerceIn(-12f, 12f),
        distortion = distortion,
        volume = volume,
        robot = base.robot || robot,
    )

    val hasExtras get() = abs(pitchTweak) > 0.01f || distortion > 0.005f || abs(volume - 1f) > 0.005f || (robot && !base.robot)

    fun extrasText(): String {
        val parts = mutableListOf<String>()
        if (abs(pitchTweak) > 0.01f) parts += "pitch " + (if (pitchTweak > 0) "+" else "") + fmt(pitchTweak)
        if (distortion > 0.005f) parts += "distortion ${(distortion * 100).toInt()}%"
        if (abs(volume - 1f) > 0.005f) parts += "volume ${(volume * 100).toInt()}%"
        if (robot && !base.robot) parts += "robot"
        return parts.joinToString(" · ")
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, 0).edit()
            .putInt("preset", preset).putFloat("pitchTweak", pitchTweak)
            .putFloat("distortion", distortion).putFloat("volume", volume)
            .putBoolean("robotExtra", robot).apply()
    }

    companion object {
        const val PREFS = "jaxman.voicechanger.v2"

        fun load(ctx: Context): VoiceState {
            val p = ctx.getSharedPreferences(PREFS, 0)
            return VoiceState(
                p.getInt("preset", 0).coerceIn(0, PRESETS.size - 1), p.getFloat("pitchTweak", 0f),
                p.getFloat("distortion", 0f), p.getFloat("volume", 1f), p.getBoolean("robotExtra", false),
            )
        }

        private fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else "%.1f".format(v)
    }
}
