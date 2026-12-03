package app.jaxman.voicechanger

import android.content.Context
import kotlin.math.abs

/** Everything the voice effect needs. Pitch in semitones, distortion 0..1, volume 0..2. */
data class VoiceSettings(
    val pitch: Float = 0f,
    val distortion: Float = 0f,
    val volume: Float = 1f,
    val robot: Boolean = false,
) {
    fun matches(o: VoiceSettings) =
        abs(pitch - o.pitch) < 0.01f && abs(distortion - o.distortion) < 0.005f &&
            abs(volume - o.volume) < 0.005f && robot == o.robot

    val isOff get() = matches(VoiceSettings())

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, 0).edit()
            .putFloat("pitch", pitch).putFloat("distortion", distortion)
            .putFloat("volume", volume).putBoolean("robot", robot).apply()
    }

    companion object {
        const val PREFS = "jaxman.voicechanger"

        fun load(ctx: Context): VoiceSettings {
            val p = ctx.getSharedPreferences(PREFS, 0)
            return VoiceSettings(
                p.getFloat("pitch", 0f), p.getFloat("distortion", 0f),
                p.getFloat("volume", 1f), p.getBoolean("robot", false),
            )
        }
    }
}

/** A dial stop: a named preset at an angle (0 = right, 90 = up). */
data class Preset(val label: String, val angle: Float, val settings: VoiceSettings)

val PRESETS = listOf(
    Preset("Off", 225f, VoiceSettings()),
    Preset("Deep", 135f, VoiceSettings(pitch = -5f)),
    Preset("Robot", 45f, VoiceSettings(robot = true)),
    Preset("Baby", -45f, VoiceSettings(pitch = 9.5f)),
)

fun presetFor(s: VoiceSettings): Int = PRESETS.indexOfFirst { it.settings.matches(s) }
