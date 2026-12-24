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

    /** The next look at the waiting processes after one that found some missing: growing, at most five minutes. */
    fun nextCheckDelay(previousMs: Long): Long = (previousMs * 2).coerceAtMost(300_000L)

    /** Why nothing (or not everything) waits, in words for core_status; null when the reason is not known. */
    fun waitingReason(installed: Boolean, enabled: Boolean, serviceUp: Boolean, powerSave: Boolean, lowMemory: Boolean,
                      starting: Boolean, lastError: String?): String? = when {
        !installed -> "not installed in this build"
        !enabled -> "switched off"
        !serviceUp -> "service stopped"
        powerSave -> "battery saver"
        lowMemory -> "low memory"
        starting -> "starting"
        else -> lastError
    }

    /** ComponentCallbacks2 levels that mean "give memory back"; 20 (UI hidden) is not memory pressure. */
    fun isMemoryPressure(trimLevel: Int): Boolean = trimLevel == 10 || trimLevel == 15 || trimLevel >= 40
}

/**
 * At most one idle, already initialised process. [take] hands it out and empties the slot, so a process is never used
 * twice; a dead one is thrown away and the caller starts normally.
 *
 * [start] runs outside the lock (it may unpack the runtimes first), so [drop] and [take] never wait for it: a drop
 * during a start marks that start as stale and its process is killed as soon as it exists.
 */
internal class WarmSlot<P : Any>(
    private val start: () -> P?,
    private val alive: (P) -> Boolean,
    private val kill: (P) -> Unit,
) {
    private val lock = Any()
    @Volatile private var idle: P? = null
    private var starting = false
    private var drops = 0

    fun take(): P? = synchronized(lock) {
        val p = idle ?: return null
        idle = null
        if (alive(p)) return p
        kill(p)
        null
    }

    fun fill(allowed: Boolean) {
        if (!allowed) return drop()
        val before = synchronized(lock) {
            if (starting || idle?.let(alive) == true) return
            idle?.let(kill)
            idle = null
            starting = true
            drops
        }
        var made: P? = null
        try {
            made = start()
        } finally {
            synchronized(lock) {
                starting = false
                val p = made
                if (p != null) if (drops == before) idle = p else kill(p)
            }
        }
    }

    fun drop(): Unit = synchronized(lock) {
        drops++
        idle?.let(kill)
        idle = null
    }

    fun peek(): P? = idle?.takeIf(alive)
}
