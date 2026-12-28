package kr.kivilab.appbot

/**
 * One pending re-scan of the window of the last unpressed skip-ad event. A button that appears and then
 * stays still brings no further event, so an attempt made before the window or the node was readable
 * would otherwise be the only one. The re-scans are bounded ([offsetsMs] after the miss), a newer event
 * restarts them, and they are dropped on a press, on switch off, on service unbind and when a window that
 * was listed is gone. A window not listed yet is still retried. Pure, so the JVM unit tests drive it.
 */
internal class YoutubeSkipRescan(
    private val postDelayed: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val log: (String) -> Unit,
    private val offsetsMs: LongArray = longArrayOf(150L, 400L, 900L)
) {
    sealed class Result {
        object Pressed : Result()
        object SwitchOff : Result()
        data class NoPress(val stage: String) : Result()
    }

    private var pending: Runnable? = null
    private var lastLine: String? = null

    /** [result] of the event's own attempt; [listed] and [attempt] read the same window again later. */
    @Synchronized
    fun afterEvent(result: Result, listed: () -> Boolean, attempt: () -> Result) {
        cancel()
        when (result) {
            is Result.Pressed -> lastLine = null
            is Result.SwitchOff -> say(SWITCH_OFF)
            is Result.NoPress -> schedule(0, listed(), listed, attempt)
        }
    }

    @Synchronized
    fun cancel() {
        pending?.let(remove)
        pending = null
    }

    private fun schedule(step: Int, seen: Boolean, listed: () -> Boolean, attempt: () -> Result) {
        val task = object : Runnable {
            override fun run() = fire(this, step, seen, listed, attempt)
        }
        pending = task
        postDelayed(task, offsetsMs[step] - if (step == 0) 0L else offsetsMs[step - 1])
    }

    @Synchronized
    private fun fire(task: Runnable, step: Int, seen: Boolean, listed: () -> Boolean, attempt: () -> Result) {
        if (pending !== task) return
        pending = null
        val present = listed()
        if (seen && !present) return
        when (val result = attempt()) {
            is Result.Pressed -> lastLine = null
            is Result.SwitchOff -> say(SWITCH_OFF)
            is Result.NoPress ->
                if (step + 1 < offsetsMs.size) schedule(step + 1, seen || present, listed, attempt)
                else say("no press: ${result.stage}")
        }
    }

    /** Only a change is logged: without an ad every quiet moment of a video ends in the same line. */
    private fun say(line: String) {
        if (line != lastLine) log(line)
        lastLine = line
    }

    private companion object {
        const val SWITCH_OFF = "switch off"
    }
}
