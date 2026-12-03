package app.jaxman.voicechanger

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.nio.ByteBuffer

/**
 * Voice messages may not use the call engine. This covers the other ways Discord could record:
 * - OpenSL ES: already handled by the native hook, we just notice it.
 * - Java AudioRecord: we run each read() buffer through the same voice.
 * - MediaRecorder: records inside Android's media server, so it can't be changed. We report it.
 * A one-time popup says which one a voice message used (diagnostic for this version).
 */
object VoiceNotes {
    private val reported = mutableSetOf<String>()
    private var lastOpenSl = 0
    private val main = Handler(Looper.getMainLooper())

    // Which recorder voice messages use goes to the log only; all UI is Discord's own components.
    private fun report(kind: String, message: String) {
        if (VoicePanel.isInCall || !reported.add(kind)) return
        android.util.Log.i("VoiceChanger", message)
    }

    fun install(hooks: MutableList<XC_MethodHook.Unhook>) {
        hooks += XposedBridge.hookAllMethods(AudioRecord::class.java, "startRecording", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                report("audiorecord", "Voice Changer: voice message uses Java recorder, voices should apply")
            }
        })

        hooks += XposedBridge.hookAllMethods(AudioRecord::class.java, "read", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                if (!Native.loaded) return
                runCatching { process(param) }
            }
        })

        hooks += XposedBridge.hookAllMethods(MediaRecorder::class.java, "start", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                report("mediarecorder", "Voice Changer: voice message uses MediaRecorder, voices can't apply yet")
            }
        })

        // OpenSL recorders are counted natively; notice new ones outside calls.
        lastOpenSl = runCatching { Native.recorders() }.getOrDefault(0)
        main.postDelayed(object : Runnable {
            override fun run() {
                val now = runCatching { Native.recorders() }.getOrDefault(lastOpenSl)
                if (now > lastOpenSl) report("opensl", "Voice Changer: voice message uses OpenSL, voices should apply")
                lastOpenSl = now
                main.postDelayed(this, 1000)
            }
        }, 1000)
    }

    private fun process(param: XC_MethodHook.MethodHookParam) {
        val n = param.result as? Int ?: return
        if (n <= 0) return
        val rec = param.thisObject as? AudioRecord ?: return
        val ch = rec.channelCount
        val rate = rec.sampleRate
        val encoding = rec.audioFormat
        when (val buf = param.args[0]) {
            is ShortArray -> Native.processShorts(buf, param.args[1] as Int, n, ch, rate)
            is FloatArray -> Native.processFloats(buf, param.args[1] as Int, n, ch, rate)
            is ByteArray -> if (encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_DEFAULT)
                Native.processBytes(buf, param.args[1] as Int, n, ch, rate)
            is ByteBuffer -> if (buf.isDirect) {
                val isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT
                if (isFloat || encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_DEFAULT)
                    Native.processDirect(buf, buf.position(), n, isFloat, ch, rate)
            }
        }
    }
}
