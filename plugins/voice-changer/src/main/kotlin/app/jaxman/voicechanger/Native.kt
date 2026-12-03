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
        if (loaded) runCatching { setParams(v.pitch, v.distortion, v.volume, v.robot, v.flavor, v.formant, v.breath) }
    }

    fun statusSafe(): String =
        if (loaded) runCatching { status() }.getOrElse { "status failed: $it" } else installResult

    @JvmStatic external fun install(): String
    @JvmStatic external fun status(): String
    @JvmStatic external fun recorders(): Int
    @JvmStatic external fun processShorts(buf: ShortArray, off: Int, n: Int, channels: Int, rate: Int)
    @JvmStatic external fun processBytes(buf: ByteArray, off: Int, bytes: Int, channels: Int, rate: Int)
    @JvmStatic external fun processFloats(buf: FloatArray, off: Int, n: Int, channels: Int, rate: Int)
    @JvmStatic external fun processDirect(buf: java.nio.ByteBuffer, pos: Int, bytes: Int, isFloat: Boolean, channels: Int, rate: Int)
    @JvmStatic external fun javaBuffers(): Long
    @JvmStatic external fun aiRate(): Int
    @JvmStatic external fun setMonitor(on: Boolean)
    @JvmStatic external fun musicPush(samples: FloatArray, n: Int): Int
    @JvmStatic external fun musicPending(): Int
    @JvmStatic external fun musicClear()
    @JvmStatic external fun musicVolume(volume: Float)
    @JvmStatic external fun readMonitor(out: FloatArray, maxBacklog: Int): Int
    @JvmStatic external fun readCapture(out: FloatArray): Int
    @JvmStatic external fun inject(samples: FloatArray, n: Int): Int
    @JvmStatic external fun injectPending(): Int
    @JvmStatic external fun injectClear()
    @JvmStatic external fun setParams(pitch: Float, distortion: Float, volume: Float, robot: Boolean, flavor: Int, formant: Float, breath: Float)
}
