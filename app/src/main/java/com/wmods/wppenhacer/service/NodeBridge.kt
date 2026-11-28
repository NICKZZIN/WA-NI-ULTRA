package com.wmods.wppenhacer.service

object NodeBridge {

    private val NATIVE_DEPS = arrayOf(
        "bot_z",
        "bot_cares",
        "bot_sqlite3",
        "bot_crypto",
        "bot_ssl",
        "bot_cxx",
        "bot_icudata",
        "bot_icuuc",
        "bot_icui18n",
        "node_bot",
        "node_bridge"
    )

    @Volatile
    private var loaded = false

    @Volatile
    var loadError: String? = null
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            for (lib in NATIVE_DEPS) {
                System.loadLibrary(lib)
            }
            loaded = true
            loadError = null
            true
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    @JvmStatic
    external fun nativeStartNode(
        args: Array<String>,
        dataDir: String,
        certPath: String,
        logFilePath: String
    ): Int
}
