package app.jaxman.voicechanger

/** Bridge to libvoicechanger.so (OpenSL ES mic hook and voice effects). */
object Native {
    @Volatile var loaded = false
        private set
    @Volatile var installResult = "not loaded"
        private set

    /** Loads the library here so it binds to the plugin's class loader, then installs the hook. */
    fun loadAndInstall(path: String): String {
        installResult = runCatching {
            System.load(path)
            loaded = true
            install()
        }.getOrElse { "load failed: $it" }
        return installResult
    }

    fun apply(v: VoiceSettings) {
        if (loaded) runCatching { setParams(v.pitch, v.distortion, v.volume, v.robot, v.flavor) }
    }

    fun statusSafe(): String =
        if (loaded) runCatching { status() }.getOrElse { "status failed: $it" } else installResult

    @JvmStatic external fun install(): String
    @JvmStatic external fun status(): String
    @JvmStatic external fun recorders(): Int
    @JvmStatic external fun setParams(pitch: Float, distortion: Float, volume: Float, robot: Boolean, flavor: Int)
}
