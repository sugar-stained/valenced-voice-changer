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

/** A base voice. Its place in PRESETS is saved in settings and share codes, so only ever append. */
data class Preset(
    val label: String,
    val pitch: Float = 0f,
    val robot: Boolean = false,
    val flavor: Int = 0,
    val formant: Float = 0f, // 0 = resonances follow the pitch (classic shifter)
    val breath: Float = 0f,
)

val PRESETS = listOf(
    Preset("Off"),                                           // 0
    Preset("Deep", pitch = -5f),                             // 1
    Preset("Robot", robot = true),                           // 2
    Preset("Baby", pitch = 9.5f),                            // 3
    Preset("High pitched", pitch = 12f, flavor = 1),         // 4
    Preset("Annoying", flavor = 2),                          // 5
    Preset("Cave", flavor = 5),                              // 6
    Preset("Underwater", flavor = 6),                        // 7
    Preset("Walkie talkie", flavor = 7),                     // 8
    Preset("Demon", pitch = -9f, flavor = 8, formant = 0.82f), // 9
    Preset("Alien", pitch = 3f, flavor = 9),                 // 10
    Preset("Glitch", flavor = 10),                           // 11
    Preset("Megaphone", flavor = 11),                        // 12
    // Natural female voice: pitch follows your own voice to ~255 Hz (PSOLA, keeps the throat shape), throat 17% smaller, female EQ.
    Preset("Mommy", flavor = 12, formant = 1.17f, breath = 0.15f), // 13
)

/** The main dial: (index into PRESETS, angle). */
val MAIN_DIAL = listOf(0 to 225f, 13 to 180f, 1 to 135f, 2 to 90f, 3 to 45f, 4 to 0f, 5 to -45f)

/** The bigger "More" dial. */
val MORE_DIAL = listOf(
    0 to 225f, 6 to 186.4f, 7 to 147.9f, 8 to 109.3f, 9 to 70.7f, 10 to 32.1f, 11 to -6.4f, 12 to -45f,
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
    val formantTweak: Float = 0f, // percent, -40..+40: negative = bigger-sounding person, positive = smaller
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
        if (abs(formantTweak) > 0.5f) parts += (if (formantTweak < 0) "bigger " else "smaller ") + "${abs(formantTweak).toInt()}%"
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
