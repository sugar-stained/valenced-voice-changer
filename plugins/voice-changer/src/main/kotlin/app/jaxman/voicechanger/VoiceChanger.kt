@file:JvmName("VoiceChanger")

package app.jaxman.voicechanger

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import app.valenced.plugins.plugin
import app.valenced.xposed.api.registerNativeMethod
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/*
 * TEST BUILD (0.1.0)
 *
 * Goal: find out whether Discord reads the microphone through Android's Java AudioRecord API.
 * - Hooks AudioRecord.startRecording and every AudioRecord.read overload inside Discord.
 * - Shows a toast the first time each hook fires.
 * - Applies an obvious "robot" ring-modulation effect to the mic audio, so a friend in the call
 *   can confirm the change actually reaches other people.
 */

private const val ROBOT_HZ = 70.0
private const val ROBOT_GAIN = 1.4f

private object State {
    val starts = AtomicLong(0)
    val reads = AtomicLong(0)
    val processed = AtomicLong(0)
    @Volatile var lastFormat: String = "none"
    @Volatile var toastedStart = false
    @Volatile var toastedRead = false
    @Volatile var context: Context? = null
    @Volatile var lastError: String? = null
    val created = AtomicLong(0)
    @Volatile var toastedCreate = false
    @Volatile var toastedCall = false
    @Volatile var probes: String = "none"
    @Volatile var native: String = "not loaded"
    @Volatile var activity: java.lang.ref.WeakReference<android.app.Activity>? = null
    val webrtcCalls: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    var phase = 0.0
}

private val hooks = mutableListOf<XC_MethodHook.Unhook>()

private fun toast(message: String) {
    val ctx: Context = State.context ?: currentApp() ?: return
    Handler(Looper.getMainLooper()).post {
        runCatching { Toast.makeText(ctx, message, Toast.LENGTH_LONG).show() }
    }
}

private fun currentApp(): Context? = runCatching {
    Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
}.getOrNull()

private fun report(): String {
    val calls = State.webrtcCalls.toList().take(8).joinToString(",").ifEmpty { "none" }
    return "recorders ${State.created.get()}, starts ${State.starts.get()}, reads ${State.reads.get()}, webrtc: $calls"
}

/** Lists the audio-related native libraries loaded in Discord's process right now. */
private fun audioLibs(): String {
    val wanted = Regex("(?i)(aaudio|opensl|oboe|audio|discord|voice|media|webrtc|krisp|rtc)")
    val libs = runCatching {
        java.io.File("/proc/self/maps").readLines()
            .mapNotNull { line -> line.substringAfterLast(' ', "").takeIf { it.endsWith(".so") } }
            .map { it.substringAfterLast('/') }
            .filter { wanted.containsMatchIn(it) }
            .distinct()
            .sorted()
    }.getOrElse { listOf("error: $it") }
    return libs.joinToString("\n").ifEmpty { "none" }
}

private fun showLibs() {
    val nativeStatus = runCatching { Native.status() }.getOrElse { "unavailable (${State.native})" }
    val text = "OpenSL hook: " + nativeStatus + "\n\nJava mic: " + report() +
        "\n\nAudio libraries loaded:\n" + audioLibs()
    val act = State.activity?.get()
    if (act == null || act.isFinishing) {
        toast("VC 15s: " + text.take(300))
        return
    }
    runCatching {
        android.app.AlertDialog.Builder(act)
            .setTitle("Voice Changer test 0.2.0")
            .setMessage(text)
            .setPositiveButton(android.R.string.ok) { d, _ -> d.dismiss() }
            .show()
    }.onFailure { toast("VC 15s: " + text.take(300)) }
}

private fun clamp(x: Float): Float = if (x > 1f) 1f else if (x < -1f) -1f else x

/** Ring modulation: multiplies the voice by a low sine wave, giving a robotic, metallic sound. */
@Synchronized
private fun robot(count: Int, channels: Int, sampleRate: Int, get: (Int) -> Float, set: (Int, Float) -> Unit) {
    val ch = if (channels < 1) 1 else channels
    val rate = if (sampleRate <= 0) 48000 else sampleRate
    val step = 2.0 * PI * ROBOT_HZ / rate
    var phase = State.phase
    for (i in 0 until count) {
        val carrier = sin(phase).toFloat()
        set(i, clamp(get(i) * carrier * ROBOT_GAIN))
        if (i % ch == ch - 1) {
            phase += step
            if (phase > 2.0 * PI) phase -= 2.0 * PI
        }
    }
    State.phase = phase
}

private fun processRead(param: XC_MethodHook.MethodHookParam) {
    val result = param.result as? Int ?: return
    if (result <= 0) return
    val rec = param.thisObject as? AudioRecord ?: return
    val encoding = rec.audioFormat
    val channels = rec.channelCount
    val rate = rec.sampleRate
    val is16 = encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_DEFAULT
    val isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT

    when (val buf = param.args[0]) {
        is ShortArray -> {
            val off = param.args[1] as Int
            State.lastFormat = "short[] ${rate}Hz x$channels"
            robot(result, channels, rate,
                { i -> buf[off + i] / 32768f },
                { i, v -> buf[off + i] = (v * 32767f).toInt().toShort() })
        }
        is FloatArray -> {
            val off = param.args[1] as Int
            State.lastFormat = "float[] ${rate}Hz x$channels"
            robot(result, channels, rate, { i -> buf[off + i] }, { i, v -> buf[off + i] = v })
        }
        is ByteArray -> {
            if (!is16) return
            val off = param.args[1] as Int
            State.lastFormat = "byte[] ${rate}Hz x$channels"
            val samples = result / 2
            robot(samples, channels, rate,
                { i ->
                    val p = off + i * 2
                    ((buf[p].toInt() and 0xFF) or (buf[p + 1].toInt() shl 8)).toShort() / 32768f
                },
                { i, v ->
                    val s = (v * 32767f).toInt()
                    val p = off + i * 2
                    buf[p] = (s and 0xFF).toByte()
                    buf[p + 1] = ((s shr 8) and 0xFF).toByte()
                })
        }
        is ByteBuffer -> {
            // AudioRecord writes little-endian samples starting at the buffer's position.
            val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val start = buf.position()
            if (is16) {
                State.lastFormat = "ByteBuffer pcm16 ${rate}Hz x$channels"
                robot(result / 2, channels, rate,
                    { i -> b.getShort(start + i * 2) / 32768f },
                    { i, v -> b.putShort(start + i * 2, (v * 32767f).toInt().toShort()) })
            } else if (isFloat) {
                State.lastFormat = "ByteBuffer float ${rate}Hz x$channels"
                robot(result / 4, channels, rate,
                    { i -> b.getFloat(start + i * 4) },
                    { i, v -> b.putFloat(start + i * 4, v) })
            } else {
                return
            }
        }
        else -> return
    }
    State.processed.incrementAndGet()
}

@Suppress("UNUSED")
val voiceChanger = plugin {
    start {
        log.i("Voice Changer ${manifest.version} loading in ${appInfo.packageName}")

        // Native OpenSL ES hook (Discord records the mic in C++ through OpenSL).
        State.native = runCatching {
            val abi = if (android.os.Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"
            val lib = java.io.File(pluginDir, "assets/lib/$abi/libvoicechanger.so")
            if (!lib.isFile) error("missing ${lib.path}")
            Native.load(lib.absolutePath)
            Native.install()
        }.getOrElse { "load failed: $it" }
        log.i("Voice Changer native: ${State.native}")

        // Which Java audio classes does this Discord build contain?
        val probes = listOf(
            "org.webrtc.audio.WebRtcAudioRecord",
            "org.webrtc.voiceengine.WebRtcAudioRecord",
            "co.discord.media_engine.Connection",
            "com.discord.media.engine.MediaEngine",
        ).associateWith { name -> runCatching { Class.forName(name, false, classLoader) }.isSuccess }
        State.probes = probes.filterValues { it }.keys.joinToString { it.removePrefix("org.webrtc.") }.ifEmpty { "none" }

        // Watch every method of the WebRTC recorder classes Discord ships.
        probes.filterValues { it }.keys.filter { it.endsWith("WebRtcAudioRecord") }.forEach { name ->
            val cls = Class.forName(name, false, classLoader)
            val watcher = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    State.webrtcCalls.add(param.method.name)
                }
            }
            cls.declaredMethods
                .filter { !java.lang.reflect.Modifier.isAbstract(it.modifiers) && !java.lang.reflect.Modifier.isNative(it.modifiers) }
                .forEach { m -> runCatching { hooks += XposedBridge.hookMethod(m, watcher) } }
            cls.declaredConstructors.forEach { c -> runCatching { hooks += XposedBridge.hookMethod(c, watcher) } }
        }
        log.i("Voice Changer class probes: $probes")

        withAppActivity { activity ->
            State.context = activity.applicationContext
            State.activity = java.lang.ref.WeakReference(activity)
            toast("Voice Changer ${manifest.version} loaded. Native hook: ${State.native}")
        }

        // Fires when any app code creates a mic recorder.
        hooks += XposedBridge.hookAllConstructors(AudioRecord::class.java, object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                State.created.incrementAndGet()
                if (!State.toastedCreate) {
                    State.toastedCreate = true
                    toast("Voice Changer: mic recorder created (Java AudioRecord)")
                }
            }
        })

        // Fires when Discord switches the phone into call mode, which proves we're in a call.
        hooks += XposedBridge.hookAllMethods(android.media.AudioManager::class.java, "setMode", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val mode = param.args.getOrNull(0) as? Int ?: return
                if (mode == android.media.AudioManager.MODE_IN_COMMUNICATION && !State.toastedCall) {
                    State.toastedCall = true
                    val h = Handler(Looper.getMainLooper())
                    h.postDelayed({ toast("VC 4s: " + report()) }, 4000)
                    h.postDelayed({ showLibs() }, 15000)
                }
            }
        })

        hooks += XposedBridge.hookAllMethods(AudioRecord::class.java, "startRecording", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                State.starts.incrementAndGet()
                if (!State.toastedStart) {
                    State.toastedStart = true
                    toast("Voice Changer: mic started (Java AudioRecord)")
                }
            }
        })

        hooks += XposedBridge.hookAllMethods(AudioRecord::class.java, "read", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                State.reads.incrementAndGet()
                try {
                    processRead(param)
                } catch (t: Throwable) {
                    // Never let the effect break Discord's audio.
                    State.lastError = t.toString()
                }
                if (!State.toastedRead) {
                    State.toastedRead = true
                    toast("Voice Changer: mic hook works! Robot voice is ON")
                }
            }
        })

        log.i("Voice Changer hooked ${hooks.size} AudioRecord methods")

        registerNativeMethod("${manifest.id}.status") { _ ->
            mapOf(
                "hooks" to hooks.size.toString(),
                "created" to State.created.get().toString(),
                "probes" to State.probes,
                "report" to report(),
                "libs" to audioLibs(),
                "native" to (runCatching { Native.status() }.getOrElse { State.native }),
                "starts" to State.starts.get().toString(),
                "reads" to State.reads.get().toString(),
                "processed" to State.processed.get().toString(),
                "format" to State.lastFormat,
                "error" to (State.lastError ?: "none"),
            )
        }
    }

    stop {
        hooks.forEach { runCatching { it.unhook() } }
        hooks.clear()
        log.i("Voice Changer unloaded")
    }
}
