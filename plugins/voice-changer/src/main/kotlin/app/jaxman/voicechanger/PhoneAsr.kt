package app.jaxman.voicechanger

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Free speech-to-text using the phone's own recognizer (Android 13+). We hand it the audio we
 * captured instead of letting it open the mic, through EXTRA_AUDIO_SOURCE.
 */
object PhoneAsr {
    private val main = Handler(Looper.getMainLooper())

    // Discord's app doesn't declare that it uses speech services, so Android may hide them from
    // "is it available?" checks. Instead we just try each way to reach one.
    private const val GOOGLE = "com.google.android.googlequicksearchbox/com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
    @Volatile private var working = -1 // index of the way that worked last time

    fun available(): Boolean = Build.VERSION.SDK_INT >= 33

    /** Tries on-device, then Google by name, then the default recognizer. */
    fun transcribe(ctx: Context, pcm16: ByteArray, rate: Int): String {
        if (Build.VERSION.SDK_INT < 33) error("phone speech recognition needs Android 13+ (this phone is ${Build.VERSION.SDK_INT})")
        val ways = listOf("on-device", "Google", "default")
        val order = if (working >= 0) listOf(working) + ways.indices.filter { it != working } else ways.indices.toList()
        val errors = mutableListOf<String>()
        for (i in order) {
            val r = runCatching { attempt(ctx, i, pcm16, rate) }
            if (r.isSuccess) { working = i; return r.getOrThrow() }
            errors += "${ways[i]}: ${r.exceptionOrNull()?.message}"
        }
        error("phone recognizer failed (" + errors.joinToString("; ") + ")")
    }

    private fun create(ctx: Context, way: Int): SpeechRecognizer = when (way) {
        0 -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        1 -> SpeechRecognizer.createSpeechRecognizer(ctx, android.content.ComponentName.unflattenFromString(GOOGLE))
        else -> SpeechRecognizer.createSpeechRecognizer(ctx)
    }

    /** Blocking. Returns the text, "" if nothing was understood. Throws if the recognizer fails. */
    private fun attempt(ctx: Context, way: Int, pcm16: ByteArray, rate: Int): String {
        val done = CountDownLatch(1)
        var text = ""
        var failure: String? = null

        main.post {
            val rec = runCatching { create(ctx, way) }.getOrElse {
                failure = "can't create (${it.javaClass.simpleName})"; done.countDown(); return@post
            }
            val pipe = ParcelFileDescriptor.createPipe()
            // Our copy of the read end must stay open until the recognizer has the request,
            // which is sent asynchronously. Close it only once we have an answer.
            fun finish() {
                runCatching { rec.destroy() }
                runCatching { pipe[0].close() }
                done.countDown()
            }
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    finish()
                }
                override fun onError(error: Int) {
                    // No match = nothing understood, not a real failure.
                    if (error != SpeechRecognizer.ERROR_NO_MATCH) failure = errorName(error)
                    finish()
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                if (way == 0) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            runCatching { rec.startListening(intent) }.onFailure {
                failure = "can't start (${it.javaClass.simpleName})"; finish(); return@post
            }

            // Feed the sentence, then a second of silence so it knows we're done.
            Thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                        out.write(pcm16)
                        out.write(ByteArray(rate * 2))
                    }
                }
            }.start()
        }

        if (!done.await(15, TimeUnit.SECONDS)) error("timed out")
        Thread.sleep(150) // let the recognizer fully release before another attempt
        failure?.let { error(it) }
        return text
    }

    private fun errorName(code: Int) = when (code) {
        1 -> "network timeout"
        2 -> "network error"
        3 -> "audio error"
        4 -> "server error"
        5 -> "client error"
        6 -> "speech timeout"
        8 -> "recognizer busy"
        9 -> "no permission"
        10 -> "too many requests"
        11 -> "server disconnected"
        12 -> "language not supported"
        13 -> "language not downloaded"
        14 -> "can't check language"
        15 -> "can't watch downloads"
        else -> "error $code"
    }
}
