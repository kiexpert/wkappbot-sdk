package kr.kivilab.appbot

/** The folders of one token-carrying gh run; apart from [ExecGhAuth], whose rules touch no file. */
internal object ExecGhHome {
    /**
     * The token-carrying gh sees only its own empty folders (no alias, extension, socket or editor setting from the shared
     * home) and a PATH with nothing in it.
     */
    fun isolate(env: Map<String, String?>, root: java.io.File): Map<String, String?> {
        fun dir(name: String) = java.io.File(root, name).apply { mkdirs() }.path
        return env + mapOf("HOME" to dir("home"), "GH_CONFIG_DIR" to dir("config"), "XDG_CONFIG_HOME" to dir("xdg-config"),
            "XDG_DATA_HOME" to dir("data"), "XDG_STATE_HOME" to dir("state"), "XDG_CACHE_HOME" to dir("cache"),
            "PATH" to dir("bin"), "SHELL" to null, "GH_HOST" to null, "WKAPPBOT_CLI_SOCKET" to null)
    }
}
