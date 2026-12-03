package app.jaxman.voicechanger

import android.content.Context
import kotlin.math.abs

/** What the native effect gets. Pitch in semitones, distortion 0..1, volume 0..2. */
data class VoiceSettings(
    val pitch: Float = 0f,
    val distortion: Float = 0f,
    val volume: Float = 1f,
    val robot: Boolean = false,
    val flavor: Int = 0,
    val formant: Float = 0f, // final resonance scale vs your real voice; 0 = follow the pitch
    val breath: Float = 0f,
) {
    val isOff get() = abs(pitch) < 0.01f && distortion < 0.005f && abs(volume - 1f) < 0.005f && !robot &&
        flavor == 0 && formant == 0f && breath < 0.005f
}

/** A dial stop: a base voice at an angle (0 = right, 90 = up). */
data class Preset(
    val label: String,
    val angle: Float,
    val pitch: Float = 0f,
    val robot: Boolean = false,
    val flavor: Int = 0, // 1 = high pitched (Annoying Orange tone), 2 = annoying (monotone), 3 = princess
    val formant: Float = 0f, // 0 = resonances follow the pitch (classic shifter)
    val breath: Float = 0f,
)

// Nine stops over the dial's 270 degree sweep.
val PRESETS = listOf(
    Preset("Off", 225f),
    Preset("Deep", 191.25f, pitch = -5f),
    Preset("Robot", 157.5f, robot = true),
    Preset("Baby", 123.75f, pitch = 9.5f),
    Preset("High pitched", 90f, pitch = 12f, flavor = 1),
    Preset("Annoying", 56.25f, flavor = 2),
    Preset("Cave", 22.5f, flavor = 5),
    Preset("Underwater", -11.25f, flavor = 6),
    Preset("Walkie talkie", -45f, flavor = 7),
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
    val formantTweak: Float = 0f, // percent, -40..+40: bigger or smaller sounding throat
) {
    val base get() = PRESETS[preset.coerceIn(0, PRESETS.size - 1)]

    fun toSettings(): VoiceSettings {
        val pitch = (base.pitch + pitchTweak).coerceIn(-12f, 12f)
        val formant = when {
            base.formant > 0f -> base.formant * (1f + formantTweak / 100f)
            abs(formantTweak) > 0.5f -> Math.pow(2.0, pitch / 12.0).toFloat() * (1f + formantTweak / 100f)
            else -> 0f
        }
        return VoiceSettings(
            pitch = pitch,
            distortion = distortion,
            volume = volume,
            robot = base.robot || robot,
            flavor = base.flavor,
            formant = formant,
            breath = base.breath,
        )
    }

    val hasExtras get() = abs(formantTweak) > 0.5f || abs(pitchTweak) > 0.01f || distortion > 0.005f || abs(volume - 1f) > 0.005f || (robot && !base.robot)

    fun extrasText(): String {
        val parts = mutableListOf<String>()
        if (abs(pitchTweak) > 0.01f) parts += "pitch " + (if (pitchTweak > 0) "+" else "") + fmt(pitchTweak)
        if (abs(formantTweak) > 0.5f) parts += "formant " + (if (formantTweak > 0) "+" else "") + "${formantTweak.toInt()}%"
        if (distortion > 0.005f) parts += "distortion ${(distortion * 100).toInt()}%"
        if (abs(volume - 1f) > 0.005f) parts += "volume ${(volume * 100).toInt()}%"
        if (robot && !base.robot) parts += "robot"
        return parts.joinToString(" · ")
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, 0).edit()
            .putInt("preset", preset).putFloat("pitchTweak", pitchTweak)
            .putFloat("distortion", distortion).putFloat("volume", volume)
            .putBoolean("robotExtra", robot).putFloat("formantTweak", formantTweak).apply()
    }

    companion object {
        const val PREFS = "jaxman.voicechanger.v2"

        fun load(ctx: Context): VoiceState {
            val p = ctx.getSharedPreferences(PREFS, 0)
            return VoiceState(
                p.getInt("preset", 0).coerceIn(0, PRESETS.size - 1), p.getFloat("pitchTweak", 0f),
                p.getFloat("distortion", 0f), p.getFloat("volume", 1f), p.getBoolean("robotExtra", false),
                p.getFloat("formantTweak", 0f),
            )
        }

        private fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else "%.1f".format(v)
    }
}
