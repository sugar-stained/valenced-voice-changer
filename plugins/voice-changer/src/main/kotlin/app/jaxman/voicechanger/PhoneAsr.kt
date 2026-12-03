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

    fun available(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }.getOrDefault(false)

    /** Blocking. Returns the text, "" if nothing was understood. Throws if the recognizer fails. */
    fun transcribe(ctx: Context, pcm16: ByteArray, rate: Int): String {
        if (Build.VERSION.SDK_INT < 33) error("phone speech recognition needs Android 13+")
        val done = CountDownLatch(1)
        var text = ""
        var failure: String? = null

        main.post {
            val rec = runCatching { SpeechRecognizer.createSpeechRecognizer(ctx) }.getOrElse {
                failure = "recognizer unavailable"; done.countDown(); return@post
            }
            val pipe = ParcelFileDescriptor.createPipe()
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    rec.destroy(); done.countDown()
                }
                override fun onError(error: Int) {
                    // 7 = no match: nothing understood, not a real failure.
                    if (error != SpeechRecognizer.ERROR_NO_MATCH) failure = "phone recognizer error $error"
                    rec.destroy(); done.countDown()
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
            }
            rec.startListening(intent)
            pipe[0].close()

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

        if (!done.await(20, TimeUnit.SECONDS)) error("phone recognizer timed out")
        failure?.let { error(it) }
        return text
    }
}
