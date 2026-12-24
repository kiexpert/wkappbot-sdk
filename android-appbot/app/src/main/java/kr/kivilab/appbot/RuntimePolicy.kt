package kr.kivilab.appbot

/** The language runtimes packaged in the APK (runtimes/prepare.py). [launcher] is the file in the native library folder. */
enum class Runtime(val command: String, val launcher: String) {
    PYTHON("python3", "libwkpython.so"),
    NODE("node", "libwknode_run.so"),
}

/** The decisions about runtimes that need no Android: the request format and when a process may wait. */
internal object RuntimePolicy {
    /** What a `--wait` launcher reads from stdin: the work folder, one NUL, then the code. */
    fun request(cwd: String, code: String): ByteArray = (cwd + "\u0000" + code).toByteArray(Charsets.UTF_8)

    fun mayWait(installed: Boolean, enabled: Boolean, serviceUp: Boolean, powerSave: Boolean, lowMemory: Boolean): Boolean =
        installed && enabled && serviceUp && !powerSave && !lowMemory

    /** ComponentCallbacks2 levels that mean "give memory back"; 20 (UI hidden) is not memory pressure. */
    fun isMemoryPressure(trimLevel: Int): Boolean = trimLevel == 10 || trimLevel == 15 || trimLevel >= 40
}

/**
 * At most one idle, already initialised process. [take] hands it out and empties the slot, so a process is never used
 * twice; a dead one is thrown away and the caller starts normally.
 */
internal class WarmSlot<P : Any>(
    private val start: () -> P?,
    private val alive: (P) -> Boolean,
    private val kill: (P) -> Unit,
) {
    private var idle: P? = null

    @Synchronized fun take(): P? {
        val p = idle ?: return null
        idle = null
        if (alive(p)) return p
        kill(p)
        return null
    }

    @Synchronized fun fill(allowed: Boolean) {
        if (!allowed) return drop()
        idle?.let { if (alive(it)) return }
        drop()
        idle = start()
    }

    @Synchronized fun drop() {
        idle?.let(kill)
        idle = null
    }

    @Synchronized fun peek(): P? = idle?.takeIf(alive)
}
