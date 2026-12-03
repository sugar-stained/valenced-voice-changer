package app.jaxman.voicechanger

import android.util.Base64
import kotlin.math.roundToInt

/**
 * Turns a saved voice into a short code you can paste in chat, like "VC1.ABCDEFG.TXlWb2ljZQ".
 * Part 1: version. Part 2: the settings packed into 5 bytes. Part 3: the name.
 */
object ShareCode {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ" // Crockford base32, no I L O U

    fun encode(p: CustomPreset): String {
        val s = p.state
        val pitch = ((s.pitchTweak + 12f) * 2f).roundToInt().coerceIn(0, 48)       // 6 bits
        val formant = (s.formantTweak + 40f).roundToInt().coerceIn(0, 80)           // 7 bits
        val dist = (s.distortion * 100f).roundToInt().coerceIn(0, 100)              // 7 bits
        val vol = (s.volume * 20f).roundToInt().coerceIn(0, 40)                     // 6 bits
        val robot = if (s.robot) 1 else 0                                           // 1 bit
        val preset = s.preset.coerceIn(0, 31)                                       // 5 bits
        var bits = 0L
        bits = (bits shl 5) or preset.toLong()
        bits = (bits shl 6) or pitch.toLong()
        bits = (bits shl 7) or formant.toLong()
        bits = (bits shl 7) or dist.toLong()
        bits = (bits shl 6) or vol.toLong()
        bits = (bits shl 1) or robot.toLong()
        // 32 bits of data -> 7 base32 characters (35 bits)
        val sb = StringBuilder()
        for (i in 6 downTo 0) sb.append(ALPHABET[((bits shr (i * 5)) and 31).toInt()])
        val name = Base64.encodeToString(p.name.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "VC1.$sb.$name"
    }

    /** Returns null if the text isn't a valid code. Accepts extra text around it. */
    fun decode(text: String): CustomPreset? {
        val m = Regex("VC1\\.([0-9A-Za-z]{7})\\.([A-Za-z0-9_-]{0,40})").find(text) ?: return null
        var bits = 0L
        for (c in m.groupValues[1].uppercase()) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            bits = (bits shl 5) or v.toLong()
        }
        val robot = (bits and 1L) == 1L; bits = bits shr 1
        val vol = (bits and 63L).toInt(); bits = bits shr 6
        val dist = (bits and 127L).toInt(); bits = bits shr 7
        val formant = (bits and 127L).toInt(); bits = bits shr 7
        val pitch = (bits and 63L).toInt(); bits = bits shr 6
        val preset = (bits and 31L).toInt()
        if (preset >= PRESETS.size || pitch > 48 || formant > 80 || dist > 100 || vol > 40) return null
        val name = runCatching { String(Base64.decode(m.groupValues[2], Base64.URL_SAFE or Base64.NO_PADDING)) }
            .getOrDefault("").trim().take(16).ifEmpty { "Shared voice" }
        return CustomPreset(
            name,
            VoiceState(preset, pitch / 2f - 12f, dist / 100f, vol / 20f, robot, (formant - 40).toFloat()),
        )
    }
}
