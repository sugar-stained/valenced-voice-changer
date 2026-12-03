package app.jaxman.voicechanger

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * AI voice through Fish Audio.
 *
 * While the AI preset is on, the native hook mutes your real mic and hands us the raw audio.
 * We cut it into sentences (by silence), send each one to Fish speech-to-text, then send the
 * text to Fish text-to-speech with your chosen voice, and feed that audio back into the call.
 */
object AiVoice {
    private const val PREFS = "jaxman.voicechanger.ai"
    private const val TTS_RATE = 24000
    private const val ASR_RATE = 16000

    @Volatile var status: String = "Off"
        private set
    var version: String = "?"
    @Volatile private var running = false
    private var thread: Thread? = null
    private val network = Executors.newSingleThreadExecutor()

    // ---- settings (stored on this phone only; the key is never logged or shown)

    fun apiKey(ctx: Context): String = ctx.getSharedPreferences(PREFS, 0).getString("key", "") ?: ""
    fun voiceId(ctx: Context): String = ctx.getSharedPreferences(PREFS, 0).getString("voice", "") ?: ""

    fun saveSettings(ctx: Context, key: String, voice: String) {
        ctx.getSharedPreferences(PREFS, 0).edit().putString("key", key.trim()).putString("voice", voice.trim()).apply()
    }

    // ---- lifecycle

    fun setEnabled(ctx: Context, on: Boolean) {
        if (on == running) return
        if (!on) {
            running = false
            thread = null
            runCatching { Native.injectClear() }
            status = "Off"
            return
        }
        running = true
        status = "Listening"
        val app = ctx.applicationContext
        thread = Thread({ listenLoop(app) }, "VoiceChanger-AI").apply { isDaemon = true; start() }
    }

    // ---- listening: split speech into sentences by silence

    private fun listenLoop(ctx: Context) {
        val chunk = FloatArray(48000)
        val sentence = ArrayList<Float>(48000 * 15)
        var speaking = false
        var silentMs = 0
        var speechMs = 0
        var noise = 0.01f
        while (running) {
            Thread.sleep(40)
            val n = runCatching { Native.readCapture(chunk) }.getOrDefault(0)
            if (n <= 0) continue
            val rate = runCatching { Native.aiRate() }.getOrDefault(48000).coerceAtLeast(8000)

            // While the AI voice is talking (plus a short tail), ignore the mic so it can't hear itself.
            if (runCatching { Native.injectPending() }.getOrDefault(0) > rate / 10) {
                speaking = false; sentence.clear(); silentMs = 0; speechMs = 0
                continue
            }

            var sum = 0f
            for (i in 0 until n) sum += chunk[i] * chunk[i]
            val rms = sqrt(sum / n)
            val ms = n * 1000 / rate
            val loud = rms > maxOf(0.015f, noise * 3f)
            if (!loud && !speaking) noise = noise * 0.95f + rms * 0.05f

            if (loud) {
                speaking = true
                silentMs = 0
                speechMs += ms
            } else if (speaking) {
                silentMs += ms
            }
            if (speaking) for (i in 0 until n) sentence.add(chunk[i])

            val tooLong = sentence.size > rate * 15
            if (speaking && (silentMs >= 700 || tooLong)) {
                if (speechMs >= 300) {
                    val audio = sentence.toFloatArray()
                    network.execute { speak(ctx, audio, rate) }
                }
                speaking = false; sentence.clear(); silentMs = 0; speechMs = 0
            }
        }
    }

    // ---- speech -> text -> AI voice

    private fun speak(ctx: Context, audio: FloatArray, rate: Int) {
        if (!running) return
        val key = apiKey(ctx)
        val voice = voiceId(ctx)
        if (key.isEmpty() || voice.isEmpty()) {
            status = "Add your Fish API key and voice ID"
            return
        }
        try {
            status = "Thinking"
            val text = toText(ctx, key, resample(audio, rate, ASR_RATE))
                .replace(Regex("<\\|[^|]*\\|>"), "")
                .replace(Regex("\\[[^\\]]*\\]"), "")
                .trim()
            if (text.isEmpty() || !running) { status = "Listening"; return }
            status = "Speaking: $text"
            synthesize(key, voice, text, rate)
            status = "Listening"
        } catch (t: Throwable) {
            status = "Error: ${t.message ?: t.javaClass.simpleName}".take(400)
        }
    }

    /** Phone recognizer first (free), Fish speech-to-text if the phone can't. */
    private fun toText(ctx: Context, key: String, audio16k: FloatArray): String {
        var phoneError = ""
        if (PhoneAsr.available()) {
            val phone = runCatching { PhoneAsr.transcribe(ctx, pcm16(audio16k), ASR_RATE) }
            phone.getOrNull()?.let { return it }
            phoneError = phone.exceptionOrNull()?.message ?: "unknown"
            status = "$phoneError, trying Fish"
        } else phoneError = "phone recognition needs Android 13+"
        return runCatching { transcribe(key, wav(audio16k, ASR_RATE)) }
            .getOrElse { throw IllegalStateException("$phoneError. Then Fish: ${it.message}") }
    }

    private fun transcribe(key: String, wavBytes: ByteArray): String {
        val boundary = "vc" + System.nanoTime()
        val conn = (URL("https://api.fish.audio/v1/asr").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("model", "transcribe-2-pro")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        DataOutputStream(conn.outputStream).use { out ->
            out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"ignore_timestamps\"\r\n\r\ntrue\r\n")
            out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"speech.wav\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            out.write(wavBytes)
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        if (code !in 200..299) error("speech-to-text $code ${errorMessage(body)}")
        return JSONObject(body).optString("text", "")
    }

    private fun synthesize(key: String, voice: String, text: String, rate: Int) {
        val conn = (URL("https://api.fish.audio/v1/tts").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10000
            readTimeout = 60000
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("model", "s2.1-pro-free") // Fish's free voice model
        }
        val req = JSONObject()
            .put("text", text)
            .put("reference_id", voice)
            .put("format", "pcm")
            .put("sample_rate", TTS_RATE)
            .put("latency", "low")
        conn.outputStream.use { it.write(req.toString().toByteArray()) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val body = conn.errorStream?.bufferedReader()?.readText() ?: ""
            conn.disconnect()
            error("text-to-speech $code ${errorMessage(body)}")
        }
        // Stream the 16-bit PCM into the call as it arrives.
        val resampler = Resampler(TTS_RATE, rate)
        val buf = ByteArray(4800)
        var carry = -1
        conn.inputStream.use { input ->
            while (running) {
                val read = input.read(buf)
                if (read <= 0) break
                val samples = ArrayList<Float>(read / 2 + 1)
                var i = 0
                if (carry >= 0) {
                    val s = ((buf[0].toInt() shl 8) or carry).toShort()
                    samples.add(s / 32768f); carry = -1; i = 1
                }
                while (i + 1 < read) {
                    val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort()
                    samples.add(s / 32768f); i += 2
                }
                if (i < read) carry = buf[i].toInt() and 0xFF
                push(resampler.run(samples.toFloatArray()))
            }
        }
        conn.disconnect()
    }

    private fun push(samples: FloatArray) {
        var off = 0
        while (off < samples.size && running) {
            val part = if (off == 0) samples else samples.copyOfRange(off, samples.size)
            val wrote = Native.inject(part, part.size)
            off += wrote
            if (off < samples.size) Thread.sleep(50)
        }
    }

    private fun errorMessage(body: String): String =
        runCatching { JSONObject(body).let { it.optString("message", it.optString("reason", "")) } }.getOrDefault("").take(300)

    // ---- audio helpers

    private fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to) return x
        val out = FloatArray((x.size.toLong() * to / from).toInt())
        val step = from.toDouble() / to
        for (i in out.indices) {
            val pos = i * step
            val i0 = pos.toInt()
            val i1 = minOf(i0 + 1, x.size - 1)
            val fr = (pos - i0).toFloat()
            out[i] = x[i0] + (x[i1] - x[i0]) * fr
        }
        return out
    }

    private fun pcm16(x: FloatArray): ByteArray {
        val data = ByteArray(x.size * 2)
        for (i in x.indices) {
            val s = (x[i].coerceIn(-1f, 1f) * 32767f).toInt()
            data[i * 2] = (s and 0xFF).toByte()
            data[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return data
    }

    private fun wav(x: FloatArray, rate: Int): ByteArray {
        val data = pcm16(x)
        val out = ByteArrayOutputStream(data.size + 44)
        fun int(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun short(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray()); int(36 + data.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); int(16); short(1); short(1); int(rate); int(rate * 2); short(2); short(16)
        out.write("data".toByteArray()); int(data.size); out.write(data)
        return out.toByteArray()
    }

    /** Streaming linear resampler that keeps its position between chunks. */
    private class Resampler(private val from: Int, private val to: Int) {
        private var pos = 0.0
        private var last = 0f
        fun run(x: FloatArray): FloatArray {
            if (from == to || x.isEmpty()) return x
            val step = from.toDouble() / to
            val out = ArrayList<Float>((x.size * to / from) + 2)
            // pos is measured from the sample before x[0] (which is `last`).
            while (pos < x.size) {
                val i0 = pos.toInt()
                val a = if (i0 == 0) last else x[i0 - 1]
                val b = x[minOf(i0, x.size - 1)]
                val fr = (pos - i0).toFloat()
                out.add(a + (b - a) * fr)
                pos += step
            }
            pos -= x.size
            last = x[x.size - 1]
            return out.toFloatArray()
        }
    }
}
