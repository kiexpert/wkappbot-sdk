package kr.kivilab.appbot

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * `--model agy` on the phone: the local Antigravity CLI runs one one-shot per sector. Pure Kotlin; the Android parts (the store flag,
 * the download, the process runner, the mailbox) come in as functions so the road is unit-testable on the JVM.
 * Order: store build refused, program downloaded once, sign-in checked, then one sector started and its answer delivered under its id.
 */
internal class AgyDispatch(
    private val play: Boolean,
    private val program: File,
    private val workRoot: File,
    private val home: File,
    private val install: (File) -> AgyRelease.Installed,
    private val run: (List<String>, File, File, Long, AgyHookWatch?) -> AgyRun,
    private val deliver: (String) -> Unit,
    private val newSector: () -> String = { java.util.UUID.randomUUID().toString().replace("-", "").take(12) },
    private val background: (() -> Unit) -> Unit = { Thread(it, "agy-sector").start() },
    /** A program already present here (the home folder copy) is used as it is, with the same file check, so nothing is downloaded twice. */
    private val alternate: File? = null,
    /** The family hook must be installed and read back before anything starts; the default refuses, so nothing runs unwired. */
    private val hooks: () -> FamilyHookResult = { FamilyHookResult.NotReady("the family hook is not wired") },
    /** The stored first-task proof; without it every run stays unproven and says so. */
    private val proof: AgyProof? = null,
    private val hookLineMs: Long = HOOK_LINE_MS,
) {
    sealed class Reply {
        class Started(val sector: String) : Reply()
        object NeedsLogin : Reply()
        class Refused(val code: String, val message: String) : Reply()
    }

    private val installLock = Any()

    /** Answers through [answer] before it returns; a started sector's result comes later through [deliver] as `[sector ID] text`. */
    fun start(model: String, brief: String, answer: (Reply) -> Unit) {
        if (play) return answer(Reply.Refused("not_available_in_this_build", "the Google Play build does not run a local agy CLI; ask a paired AI instead"))
        if (!AgyCommand.isLocal(model)) return answer(Reply.Refused("not_local_model", "$model is not an agy model"))
        if (running.incrementAndGet() > MAX_SECTORS) {
            running.decrementAndGet()
            return answer(Reply.Refused("agy_busy", "two agy sectors already run; wait for one to finish"))
        }
        var holding = true
        try {
            (hooks() as? FamilyHookResult.NotReady)?.let { return answer(Reply.Refused("hooks_not_ready", it.reason)) }
            if (present() == null) ensureProgram()?.let { return answer(Reply.Refused("install_failed", it)) }
            val bin = (present() ?: program).path
            if (!PROCESS.tryAcquire()) return answer(Reply.Refused("agy_busy", "an agy process is running; one runs at a time so its log lines are its own"))
            val version: String?
            try {
                // agy 1.6.4 writes no log for `login --status` (measured on a phone), so a missing line says nothing here;
                // every run that can use a tool still needs its own line, see work().
                val (st, badHook) = watched(AgyCommand.statusArgs(bin), workRoot, STATUS_MS, lineRequired = false)
                val v = if (st.timedOut) AgyCommand.Verdict.FAILED else AgyCommand.verdict(AgyCommand.Kind.STATUS, st.exit, st.output)
                // A not-signed-in answer starts nothing, so it is reported as such even when no hook line came with it.
                if (st.stopped == null && v == AgyCommand.Verdict.NEEDS_LOGIN) return answer(Reply.NeedsLogin)
                if (st.stopped == null && v == AgyCommand.Verdict.FAILED) {
                    return answer(Reply.Refused("status_failed", AgyCommand.reply(AgyCommand.Verdict.FAILED, st.output)))
                }
                if (badHook != null) return answer(Reply.Refused("hooks_not_logged", "$badHook; no sector was started"))
                version = run(AgyCommand.versionArgs(bin), workRoot, home, STATUS_MS, null)
                    .takeIf { it.exit == 0 && !it.timedOut }?.output?.lines()?.lastOrNull { it.isNotBlank() }
            } finally {
                PROCESS.release()
            }
            val sector = newSector()
            val dir = File(workRoot, "sector-$sector").apply { mkdirs() }
            holding = false // the background owns the slot from here and frees it in its finally
            answer(Reply.Started(sector))
            background {
                PROCESS.acquireUninterruptibly()
                try {
                    deliver("[sector $sector] " + work(bin, model, brief, dir, version))
                } catch (e: Exception) {
                    deliver("[sector $sector] " + AgyCommand.reply(AgyCommand.Verdict.FAILED, e.javaClass.simpleName))
                } finally {
                    PROCESS.release()
                    running.decrementAndGet()
                }
            }
        } finally {
            if (holding) running.decrementAndGet()
        }
    }

    /** One watched agy process. With [lineRequired] the second value is null only when this start's own lines show a loaded hook and no failure. */
    private fun watched(argv: List<String>, cwd: File, ms: Long, lineRequired: Boolean = true): Pair<AgyRun, String?> {
        val watch = AgyHookWatch(AgyHookLines.logDir(home), hookLineMs, lineRequired)
        val r = run(argv, cwd, home, ms, watch)
        return r to (r.stopped ?: watch.check(r.output, 0, true))
    }

    /** The first-task proof when this agy, app and hook have none yet, then the brief. Both run in plan mode. */
    private fun work(bin: String, model: String, brief: String, dir: File, version: String?): String {
        var name = model
        // A refused model name starts nothing, so one more start with a name from agy's own list is safe.
        fun ask(prompt: String, ms: Long): Pair<AgyRun, String?> {
            val first = watched(AgyCommand.oneShotArgs(bin, name, prompt), dir, ms)
            if (first.first.exit == 0 || first.first.timedOut) return first
            name = AgyCommand.replacement(name, first.first.output) ?: return first
            return watched(AgyCommand.oneShotArgs(bin, name, prompt), dir, ms)
        }
        val key = proof?.key(version)
        var unproven: String? = null
        if (proof == null || !proof.isProven(key)) {
            val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
            val (probe, noHook) = ask(AgyProof.prompt(nonce), PROBE_MS)
            if (noHook != null) return stopped(noHook)
            unproven = when {
                proof == null -> "no proof store is wired"
                !proof.refused(nonce) -> "the hook recorded no refusal of the first-task command" + if (probe.timedOut) " (it timed out)" else ""
                key == null -> "the agy version, app version or hook file could not be read"
                else -> { proof.save(key); null }
            }
        }
        val (one, noHook) = ask(brief + "\n" + AgyCommand.SHELL_NOTE, SECTOR_MS)
        if (noHook != null) return stopped(noHook)
        val v = if (one.timedOut) AgyCommand.Verdict.FAILED else AgyCommand.verdict(AgyCommand.Kind.ONE_SHOT, one.exit, one.output)
        val text = if (one.timedOut) "timed out after 20 minutes" else one.output
        return AgyCommand.reply(v, text) + (unproven?.let { "\n(plan mode only, hook not proven: $it)" } ?: "")
    }

    private fun stopped(reason: String) = AgyCommand.reply(AgyCommand.Verdict.FAILED, "stopped: $reason; the answer is discarded")

    /** Downloads the program once; a second caller waits on the lock and then finds it. Returns null when ready, else the failure code. */
    private fun ensureProgram(): String? = synchronized(installLock) {
        if (present() != null) return null
        (install(program) as? AgyRelease.Installed.Failed)?.code
    }

    /** The first candidate that is already a file: the app copy, then the home-folder copy. */
    private fun present(): File? = listOfNotNull(program, alternate).firstOrNull { it.isFile }

    companion object {
        const val MAX_SECTORS = 2
        const val SECTOR_MS = 20 * 60_000L
        const val STATUS_MS = 60_000L
        /** A start with no hook line after this long is stopped. UNVERIFIED on a phone: how soon agy 1.6.4 writes the line. */
        const val HOOK_LINE_MS = 10_000L
        const val PROBE_MS = 3 * 60_000L
        /** App-wide: a dispatcher is built per call, and two live agy processes would share one log folder. */
        private val PROCESS = java.util.concurrent.Semaphore(1)
        /** App-wide like PROCESS: a per-object counter let every new dispatcher start its own MAX_SECTORS sectors. */
        private val running = AtomicInteger(0)

        /** Unit-test hook only: a sector parked in a test queue must not count against the next test. */
        internal fun resetSectorCountForTests() = running.set(0)
    }
}
