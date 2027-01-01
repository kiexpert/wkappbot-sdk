package kr.kivilab.appbot

import org.json.JSONObject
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
    /** Records refusals, starts and outcomes for `agent usage --model agy` (best-effort; never affects a sector). */
    private val ledger: AgyUsageLedger? = null,
    private val hookLineMs: Long = HOOK_LINE_MS,
) {
    private fun note(event: String, fields: JSONObject.() -> Unit = {}) {
        try {
            ledger?.record(event, fields = fields)
        } catch (e: Exception) {
            // a measurement never breaks or changes a sector
        }
    }
    sealed class Reply {
        class Started(val sector: String) : Reply()
        object NeedsLogin : Reply()
        class Refused(val code: String, val message: String) : Reply()
    }

    private val installLock = Any()

    /** Answers through [answer] before it returns; a started sector's result comes later through [deliver] as `[sector ID] text`. */
    fun start(model: String, brief: String, answer: (Reply) -> Unit) {
        if (play) {
            note("refused") { put("code", "not_available_in_this_build") }
            return answer(Reply.Refused("not_available_in_this_build", "the Google Play build does not run a local agy CLI; ask a paired AI instead"))
        }
        if (!AgyCommand.isLocal(model)) {
            note("refused") { put("code", "not_local_model") }
            return answer(Reply.Refused("not_local_model", "$model is not an agy model"))
        }
        if (running.incrementAndGet() > MAX_SECTORS) {
            running.decrementAndGet()
            note("refused") { put("code", "agy_busy") }
            return answer(Reply.Refused("agy_busy", "two agy sectors already run; wait for one to finish"))
        }
        var holding = true
        try {
            (hooks() as? FamilyHookResult.NotReady)?.let {
                note("refused") { put("code", "hooks_not_ready") }
                return answer(Reply.Refused("hooks_not_ready", it.reason))
            }
            if (present() == null) ensureProgram()?.let {
                note("refused") { put("code", "install_failed") }
                return answer(Reply.Refused("install_failed", it))
            }
            val bin = (present() ?: program).path
            if (!PROCESS.tryAcquire()) {
                note("refused") { put("code", "agy_busy") }
                return answer(Reply.Refused("agy_busy", "an agy process is running; one runs at a time so its log lines are its own"))
            }
            val version: String?
            try {
                // agy 1.6.4 writes no log for `login --status` (measured on a phone), so a missing line says nothing here;
                // every run that can use a tool still needs its own line, see work().
                val (st, badHook) = watched(AgyCommand.statusArgs(bin), workRoot, STATUS_MS, lineRequired = false)
                val v = if (st.timedOut) AgyCommand.Verdict.FAILED else AgyCommand.verdict(AgyCommand.Kind.STATUS, st.exit, st.output)
                // A not-signed-in answer starts nothing, so it is reported as such even when no hook line came with it.
                if (st.stopped == null && v == AgyCommand.Verdict.NEEDS_LOGIN) {
                    note("refused") { put("code", "needs_login") }
                    return answer(Reply.NeedsLogin)
                }
                if (st.stopped == null && v == AgyCommand.Verdict.FAILED) {
                    note("refused") { put("code", "status_failed") }
                    return answer(Reply.Refused("status_failed", AgyCommand.reply(AgyCommand.Verdict.FAILED, st.output)))
                }
                if (badHook != null) {
                    note("refused") { put("code", "hooks_not_logged") }
                    return answer(Reply.Refused("hooks_not_logged", "$badHook; no sector was started"))
                }
                version = run(AgyCommand.versionArgs(bin), workRoot, home, STATUS_MS, null)
                    .takeIf { it.exit == 0 && !it.timedOut }?.output?.lines()?.lastOrNull { it.isNotBlank() }
            } finally {
                PROCESS.release()
            }
            val sector = newSector()
            val dir = File(workRoot, "sector-$sector").apply { mkdirs() }
            holding = false // the background owns the slot from here and frees it in its finally
            note("start") { put("sector", sector) }
            answer(Reply.Started(sector))
            background {
                PROCESS.acquireUninterruptibly()
                var text = AgyCommand.reply(AgyCommand.Verdict.FAILED, "no result")
                var outcome = "failed"
                var rateLimited = false
                var resetAt: Long? = null
                try {
                    try {
                        val done = work(bin, model, brief, dir, version)
                        text = done.text
                        outcome = done.outcome
                        rateLimited = done.rateLimited
                        resetAt = done.resetAt
                    } catch (e: Exception) {
                        text = AgyCommand.reply(AgyCommand.Verdict.FAILED, e.javaClass.simpleName)
                    }
                    deliver("[sector $sector] " + text)
                } catch (e: Exception) {
                    runCatching { deliver("[sector $sector] " + AgyCommand.reply(AgyCommand.Verdict.FAILED, e.javaClass.simpleName)) }
                } finally {
                    note("end") {
                        put("sector", sector); put("outcome", outcome)
                        if (rateLimited) { put("rateLimited", true); resetAt?.let { put("resetAt", it) } }
                    }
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

    /** One agy sector's finished result: the delivered text, its outcome and any rate-limit sign seen in the output. */
    private class Done(val text: String, val outcome: String, val rateLimited: Boolean = false, val resetAt: Long? = null)

    /** The first-task proof when this agy, app and hook have none yet, then the brief. Both run in plan mode. */
    private fun work(bin: String, model: String, brief: String, dir: File, version: String?): Done {
        var name = model
        val seen = StringBuilder()
        // A refused model name starts nothing, so one more start with a name from agy's own list is safe.
        fun ask(prompt: String, ms: Long): Pair<AgyRun, String?> {
            val first = watched(AgyCommand.oneShotArgs(bin, name, prompt), dir, ms)
            seen.append(first.first.output).append('\n')
            if (first.first.exit == 0 || first.first.timedOut) return first
            name = AgyCommand.replacement(name, first.first.output) ?: return first
            val second = watched(AgyCommand.oneShotArgs(bin, name, prompt), dir, ms)
            seen.append(second.first.output).append('\n')
            return second
        }
        val key = proof?.key(version)
        var unproven: String? = null
        if (proof == null || !proof.isProven(key)) {
            val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
            val (probe, noHook) = ask(AgyProof.prompt(nonce), PROBE_MS)
            if (noHook != null) {
                val rl = AgyUsage.detectRateLimit(seen.toString(), System.currentTimeMillis())
                return Done(stopped(noHook), "stopped", rl != null, rl?.resetAt)
            }
            unproven = when {
                proof == null -> "no proof store is wired"
                !proof.refused(nonce) -> "the hook recorded no refusal of the first-task command" + if (probe.timedOut) " (it timed out)" else ""
                key == null -> "the agy version, app version or hook file could not be read"
                else -> { proof.save(key); null }
            }
        }
        val (one, noHook) = ask(brief + "\n" + AgyCommand.SHELL_NOTE, SECTOR_MS)
        if (noHook != null) {
            val rl = AgyUsage.detectRateLimit(seen.toString(), System.currentTimeMillis())
            return Done(stopped(noHook), "stopped", rl != null, rl?.resetAt)
        }
        val v = if (one.timedOut) AgyCommand.Verdict.FAILED else AgyCommand.verdict(AgyCommand.Kind.ONE_SHOT, one.exit, one.output)
        val text = if (one.timedOut) "timed out after 20 minutes" else one.output
        val outcome = when {
            one.timedOut -> "timeout"
            v == AgyCommand.Verdict.OK -> "ok"
            v == AgyCommand.Verdict.NEEDS_LOGIN -> "needs_login"
            else -> "failed"
        }
        // An ok answer that merely quotes "rate limit" or "usage limit" (e.g. a code review) is not a rate-limit hit.
        val rl = if (outcome == "ok") null else AgyUsage.detectRateLimit(seen.toString(), System.currentTimeMillis())
        return Done(AgyCommand.reply(v, text) + (unproven?.let { "\n(plan mode only, hook not proven: $it)" } ?: ""), outcome, rl != null, rl?.resetAt)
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

        /** How many agy sectors are alive now (for `agent usage --model agy` `measured.now`). */
        fun activeSectors(): Int = running.get()

        /** True while an agy process holds the single-process slot. */
        fun processBusy(): Boolean = PROCESS.availablePermits() == 0

        /** Unit-test hook only: a sector parked in a test queue must not count against the next test. */
        internal fun resetSectorCountForTests() = running.set(0)
    }
}
