@file:JvmName("VoiceChanger")

package app.jaxman.voicechanger

import android.media.AudioManager
import app.valenced.plugins.plugin
import app.valenced.xposed.api.registerNativeMethod
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.io.File

/*
 * Voice Changer
 *
 * Discord records the mic in C++ through OpenSL ES. libvoicechanger.so patches OpenSL's recorder
 * buffer queue so each chunk of mic audio passes through our voice effects before Discord sends it.
 *
 * This Kotlin side loads that library, shows a voice button while you're in a call, and opens the
 * voice dial when you tap it.
 */

private val hooks = mutableListOf<XC_MethodHook.Unhook>()

@Suppress("UNUSED")
val voiceChanger = plugin {
    start {
        val abi = if (android.os.Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"
        val lib = File(pluginDir, "assets/lib/$abi/libvoicechanger.so")
        val result = if (lib.isFile) Native.loadAndInstall(lib.absolutePath) else "missing ${lib.path}"
        log.i("Voice Changer ${manifest.version}: native $result")

        withAppActivity { activity -> VoicePanel.attach(activity) }

        // Discord puts the phone in "communication" mode for the length of a call.
        hooks += XposedBridge.hookAllMethods(AudioManager::class.java, "setMode", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val mode = param.args.getOrNull(0) as? Int ?: return
                VoicePanel.setInCall(mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL)
            }
        })

        // File picker results for "Play into call". dispatchActivityResult runs for every result,
        // even if Discord's activity overrides onActivityResult without calling super.
        hooks += XposedBridge.hookAllMethods(android.app.Activity::class.java, "dispatchActivityResult", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val args = param.args
                val code = args.firstOrNull { it is Int } as? Int ?: return
                if (code != VoicePanel.PICK_SONG) return
                val ints = args.filterIsInstance<Int>()
                val result = ints.getOrNull(1) ?: return
                val data = args.firstOrNull { it is android.content.Intent } as? android.content.Intent
                val uri = data?.data
                if (result == android.app.Activity.RESULT_OK && uri != null) {
                    MusicPlayer.play(param.thisObject as android.app.Activity, uri)
                }
                param.result = null // handled; don't pass our request code to Discord
            }
        })

        // Voice messages outside calls.
        VoiceNotes.install(hooks)

        // The Discord-component sheet (JS side) reads and changes everything through these.
        val id = manifest.id
        registerNativeMethod("$id.isActive") { _ -> !VoicePanel.settings.isOff }
        registerNativeMethod("$id.state") { _ -> Bridge.state() }
        registerNativeMethod("$id.setPreset") { args -> Bridge.setPreset(args); "" }
        registerNativeMethod("$id.setTweak") { args -> Bridge.setTweak(args); "" }
        registerNativeMethod("$id.reset") { _ -> Bridge.reset(); "" }
        registerNativeMethod("$id.setMonitor") { args -> Bridge.setMonitor(args) }
        registerNativeMethod("$id.music") { args -> Bridge.music(args) }
        registerNativeMethod("$id.presets") { args -> Bridge.presets(args) }

        registerNativeMethod("${manifest.id}.status") { _ ->
            mapOf(
                "native" to Native.statusSafe(),
                "state" to VoicePanel.state.toString(),
            )
        }
    }

    stop {
        hooks.forEach { runCatching { it.unhook() } }
        hooks.clear()
        Native.apply(VoiceSettings())
        MusicPlayer.stop()
        VoicePanel.setInCall(false)
        log.i("Voice Changer unloaded")
    }
}
