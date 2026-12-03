package app.jaxman.voicechanger

/** Bridge to libvoicechanger.so (OpenSL ES mic hook). */
object Native {
    /** Loads the library. Called here so it binds to the plugin's class loader. */
    fun load(path: String) = System.load(path)

    @JvmStatic external fun install(): String
    @JvmStatic external fun status(): String
    @JvmStatic external fun setEffect(effect: Int)
}
