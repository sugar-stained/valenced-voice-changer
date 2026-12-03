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

        AiVoice.version = manifest.version.toString()
        withAppActivity { activity -> VoicePanel.attach(activity) }

        // Discord puts the phone in "communication" mode for the length of a call.
        hooks += XposedBridge.hookAllMethods(AudioManager::class.java, "setMode", object : XC_MethodHook() {
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val mode = param.args.getOrNull(0) as? Int ?: return
                VoicePanel.setInCall(mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL)
            }
        })

        // Voice messages outside calls.
        VoiceNotes.install(hooks)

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
        VoicePanel.attachedActivity()?.let { AiVoice.setEnabled(it, false) }
        VoicePanel.setInCall(false)
        log.i("Voice Changer unloaded")
    }
}
