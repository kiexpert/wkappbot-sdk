package kr.kivilab.appbot

import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/** One finished or killed claude process: exit -1 when it was stopped, timedOut at the time limit. */
internal class ClaudeRun(val exit: Int, val output: String, val timedOut: Boolean)

/**
 * `--model claude*` on the phone: the local Claude Code CLI runs one one-shot per sector. Pure Kotlin; the Android parts
 * (the program file, the process runner, the mailbox) come in as functions so the road is unit-testable on the JVM.
 * Order: store build refused, the model must be a claude model, the program must already be installed, then one sector
 * is started and its answer delivered under its id.
 *
 * This road never installs anything: the explicit, opt-in `Agent.cmd --model claude --install` is the only installer, so
 * a sector call never starts a download (see [ClaudeRelease] for why the official Android build does not exist yet).
 * Like agy, the family PreToolUse hook must be installed and read back before anything runs; the default refuses, so a
 * claude sector never runs unwired.
 */
internal class ClaudeDispatch(
    private val play: Boolean,
    private val program: File,
    private val workRoot: File,
    private val home: File,
    private val run: (List<String>, File, File, Long) -> ClaudeRun,
    private val deliver: (String) -> Unit,
    private val newSector: () -> String = { java.util.UUID.randomUUID().toString().replace("-", "").take(12) },
    private val background: (() -> Unit) -> Unit = { Thread(it, "claude-sector").start() },
    /** A program already present here (the home folder copy) is used as it is, so nothing is installed twice. */
    private val alternate: File? = null,
    /** The claude PreToolUse hook must be installed and read back before anything starts; the default refuses. */
    private val hooks: () -> FamilyHookResult = { FamilyHookResult.NotReady("the claude PreToolUse hook is not wired") },
) {
    sealed class Reply {
        class Started(val sector: String) : Reply()
        class Refused(val code: String, val message: String) : Reply()
    }

    /** Answers through [answer] before it returns; a started sector's result comes later through [deliver] as `[sector ID] text`. */
    fun start(model: String, brief: String, answer: (Reply) -> Unit) {
        if (play)
            return answer(Reply.Refused("not_available_in_this_build", "the Google Play build does not run a local claude CLI; ask a paired AI instead"))
        if (!ClaudeCommand.isLocal(model))
            return answer(Reply.Refused("not_local_model", "$model is not a claude model"))
        if (!ClaudeCommand.optionSafeBrief(brief))
            return answer(Reply.Refused("invalid_brief", "a claude brief must not start with '-' (it would be read as a CLI option); nothing was started"))
        (hooks() as? FamilyHookResult.NotReady)?.let {
            return answer(Reply.Refused("hooks_not_ready", it.reason))
        }
        val bin = (present() ?: return answer(Reply.Refused("claude_not_installed",
            "the Claude Code CLI is not installed on this phone; run Agent.cmd --model $model --install once (opt-in) to try " +
                "the official Android build; no sector was started"))).path
        if (running.incrementAndGet() > MAX_SECTORS) {
            running.decrementAndGet()
            return answer(Reply.Refused("claude_busy", "two claude sectors already run; wait for one to finish"))
        }
        if (!PROCESS.tryAcquire()) {
            running.decrementAndGet()
            return answer(Reply.Refused("claude_busy", "a claude process is running; one runs at a time"))
        }
        PROCESS.release() // the background owns the slot from here and frees it in its finally
        val sector = newSector()
        val dir = File(workRoot, "sector-$sector").apply { mkdirs() }
        var handedOff = false
        try {
            answer(Reply.Started(sector))
            background {
                PROCESS.acquireUninterruptibly()
                try {
                    var text = ClaudeCommand.reply(ClaudeCommand.Verdict.FAILED, "no result")
                    try {
                        val r = run(ClaudeCommand.oneShotArgs(bin, model, brief), dir, home, SECTOR_MS)
                        text = if (r.timedOut) "timed out after 20 minutes"
                        else ClaudeCommand.reply(ClaudeCommand.verdict(r.exit, r.output), r.output)
                    } catch (e: Exception) {
                        text = ClaudeCommand.reply(ClaudeCommand.Verdict.FAILED, e.javaClass.simpleName)
                    }
                    deliver("[sector $sector] " + text)
                } finally {
                    PROCESS.release()
                    running.decrementAndGet()
                }
            }
            handedOff = true
        } finally {
            if (!handedOff) running.decrementAndGet()
        }
    }

    /** The first candidate that is already a file: the app copy, then the home-folder copy. */
    private fun present(): File? = listOfNotNull(program, alternate).firstOrNull { it.isFile }

    companion object {
        const val MAX_SECTORS = 2
        const val SECTOR_MS = 20 * 60_000L
        /** App-wide: a dispatcher is built per call, and two live claude processes would fight for the same work folder. */
        private val PROCESS = Semaphore(1)
        /** App-wide like PROCESS: a per-object counter let every new dispatcher start its own MAX_SECTORS sectors. */
        private val running = AtomicInteger(0)

        /** How many claude sectors are alive now. */
        fun activeSectors(): Int = running.get()

        /** True while a claude process holds the single-process slot. */
        fun processBusy(): Boolean = PROCESS.availablePermits() == 0

        /** Unit-test hook only: a sector parked in a test queue must not count against the next test. */
        internal fun resetSectorCountForTests() = running.set(0)
    }
}
