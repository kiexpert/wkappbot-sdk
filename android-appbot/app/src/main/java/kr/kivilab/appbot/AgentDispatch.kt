package kr.kivilab.appbot

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * `wkappbot_cli exec Agent.cmd --model M --file BRIEF` (or the core verb `agent`) on the phone: no model CLI runs here. The brief is
 * delivered to a paired, subscribed AI chosen by --model (kind sector_task), a sector id comes back at once, and the answer returns
 * through ai_recv. The same front door runs first: the device locks (McpActionGate) and the brief guard (three skill reads, and the
 * dispatched model's own reflection skill by name, as the harness brief guard already requires on the desktop).
 */
internal object AgentDispatch {
    const val MIN_SKILL_READS = 3
    /** What one command of a local sector may return, and the budget asked for it: a skill read cut on the way never counts as read. */
    const val SECTOR_OUTPUT = 60_000
    private val skillRead = Regex("""(?im)\bskill\s+read\s+\S+""")

    /**
     * The dispatched model's own reflection skill. The keys are the harness brief guard's own static map
     * (tools/wkjs/guards/pre/agent-brief.js REFL_MAP, from Get-WkAfgReflectionSkillId) plus the agy family refs the root family
     * resolver prints (tools/wkjs/root/family.js childRefs: agy, agy-gemini-pro, agy-flash) and the AgyCommand.MODELS aliases
     * (agy-pro, agy-pro-low, gemini-pro); the longest key contained in the model name wins and an equal-length tie goes to the
     * earlier key (agy before gpt, so agy-gpt is the agy family as root/family.js resolves it). Every mapped id is a skill the
     * phone catalogue serves (cloudflare-gateway/src/skills-index.json; a unit test pins that): an lite/mini agy model therefore
     * reads agy-gemini-flash-reflection, whose id the catalogue holds.
     * Null when the model has no reflection skill (a paired AI name we do not know, or bare `claude` which the harness
     * REFL_MAP also leaves unmapped: its `claude-sonnet` / `claude-opus` / `claude-haiku` names hit the `sonnet` / `opus` /
     * `haiku` keys below, exactly as the desktop resolves them).
     */
    private val REFLECTION_SKILLS = listOf(
        "agy-gemini-flash" to "agy-gemini-flash-reflection",
        "agy-gemini-pro" to "agy-gemini-pro-reflection",
        "agy-flash" to "agy-gemini-flash-reflection",
        "agy-pro" to "agy-gemini-pro-reflection",
        "gemini-pro" to "gemini-pro-reflection",
        "codex-mini" to "gpt-mini-reflection",
        "gpt-mini" to "gpt-mini-reflection",
        "gemini" to "gemini-flash-reflection",
        "flash" to "gemini-flash-reflection",
        "haiku" to "haiku-reflection",
        "sonnet" to "sonnet-reflection",
        "codex" to "gpt-reflection",
        "agy" to "agy-root-reflection",
        "gpt" to "gpt-reflection",
        "opus" to "opus-self-reflection")

    /** [newLogin]: `--new-login`, a fresh ChatGPT-plan sign-in address (the waiting one is closed); off unless asked. */
    class Request(val model: String, val brief: String, val newLogin: Boolean = false)
    /** [model] of a read-only `agent usage [--model M]` / `Agent.cmd --usage [--model M]` call: no brief, no sector, no guard. */
    sealed class Parsed {
        class Ok(val request: Request) : Parsed()
        class Usage(val model: String) : Parsed()
        /** `--install`: the explicit opt-in install of a local model CLI (`--model M --install [--version V]`, no brief, no sector). */
        class Install(val model: String, val version: String? = null) : Parsed()
        class Error(val code: String, val message: String) : Parsed()
    }

    fun matches(argv: List<String>): Boolean =
        argv.firstOrNull()?.lowercase() == "agent" ||
            (argv.firstOrNull()?.lowercase() == "exec" && argv.getOrNull(1)?.substringAfterLast('/')?.lowercase()?.let { it == "agent.cmd" || it == "agent" } == true)

    /** True for a sector call sent as ONE string: it would be split on whitespace, which breaks the brief. */
    fun sentAsString(rawArgs: Any?): Boolean = rawArgs is String && matches(McpArgs.argvOf(rawArgs))

    /** [readFile] resolves --file (the app reads it from its own files folder only). */
    fun parse(argv: List<String>, readFile: (String) -> String?): Parsed {
        val rest = if (argv.firstOrNull()?.lowercase() == "agent") argv.drop(1) else argv.drop(2)
        if (rest.firstOrNull()?.lowercase() == "usage" || "--usage" in rest) return parseUsage(rest)
        if ("--install" in rest) return parseInstall(rest)
        var model: String? = null; var file: String? = null; var inline: String? = null; var newLogin = false
        var i = 0
        while (i < rest.size) {
            when (rest[i]) {
                "--new-login" -> newLogin = true
                "--model" -> { model = rest.getOrNull(i + 1); i++ }
                "--file" -> { file = rest.getOrNull(i + 1); i++ }
                "--brief" -> { inline = rest.getOrNull(i + 1); i++ }
                else -> return Parsed.Error("invalid_arguments", "unknown argument ${rest[i]}")
            }
            i++
        }
        val m = model?.trim().orEmpty()
        if (m.isEmpty() || m.length > 40) return Parsed.Error("invalid_arguments", "--model is required (the AI that should do the sector task)")
        val brief = inline ?: file?.let { readFile(it) ?: return Parsed.Error("brief_not_found", "--file must name a brief under the app's files folder") }
            ?: return Parsed.Error("invalid_arguments", "give --file BRIEF or --brief TEXT")
        if (brief.isBlank() || brief.length > AiMailbox.MAX_TEXT - 80) return Parsed.Error("invalid_brief", "the brief is empty or too long")
        return Parsed.Ok(Request(m, brief, newLogin))
    }

    /** `usage` is the verb (first word) or `--usage` a flag; `--model` picks the model and defaults to codex, the ChatGPT-plan sector. */
    private fun parseUsage(rest: List<String>): Parsed {
        var model = "codex"
        var i = 0
        while (i < rest.size) {
            when (val word = rest[i]) {
                "--usage" -> Unit
                "usage" -> if (i != 0) return Parsed.Error("invalid_arguments", "unknown argument $word for usage")
                "--model" -> {
                    val m = rest.getOrNull(i + 1)?.trim().orEmpty()
                    if (m.isEmpty() || m.length > 40) return Parsed.Error("invalid_arguments", "--model needs the model name")
                    model = m; i++
                }
                else -> return Parsed.Error("invalid_arguments", "unknown argument $word for usage")
            }
            i++
        }
        return Parsed.Usage(model)
    }

    /** `--install --model M [--version V]`: an explicit opt-in action, not a sector; it takes no brief and runs neither guard. */
    private fun parseInstall(rest: List<String>): Parsed {
        var model: String? = null
        var version: String? = null
        var i = 0
        while (i < rest.size) {
            when (val word = rest[i]) {
                "--install" -> Unit
                "--model" -> {
                    val m = rest.getOrNull(i + 1)?.trim().orEmpty()
                    if (m.isEmpty() || m.length > 40) return Parsed.Error("invalid_arguments", "--model needs the model name")
                    model = m; i++
                }
                "--version" -> {
                    val v = rest.getOrNull(i + 1)?.trim().orEmpty()
                    if (!ClaudeRelease.validVersion(v)) return Parsed.Error("invalid_arguments", "--version needs a version like 2.1.358")
                    version = v; i++
                }
                else -> return Parsed.Error("invalid_arguments", "unknown argument $word for --install (it takes only --model and --version)")
            }
            i++
        }
        val m = model ?: return Parsed.Error("invalid_arguments", "--install needs --model (the local CLI to install, e.g. claude)")
        return Parsed.Install(m, version)
    }

    /** The dispatched model's own reflection skill id, or null when [model] has none. */
    fun reflectionSkillFor(model: String): String? {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return null
        var best: String? = null
        var bestLen = 0
        for ((key, id) in REFLECTION_SKILLS)
            if (key.length > bestLen && m.contains(key)) { bestLen = key.length; best = id }
        return best
    }

    /** True when the brief carries the whole read line `wkappbot skill read <id>` (quoted or with a sentence period is fine); a -howto or -ref sibling does not stand in for it. */
    fun namesSkillRead(brief: String, id: String): Boolean =
        Regex("""(?i)\bskill\s+read\s+["'`]?""" + Regex.escape(id) + """(?![A-Za-z0-9_-]|\.[A-Za-z0-9_-])""").containsMatchIn(brief)

    /** Brief guard: a sector must show it read its skills first, and must name the dispatched model's own reflection skill. */
    fun guard(model: String, brief: String): String? {
        if (skillRead.findAll(brief).count() < MIN_SKILL_READS)
            return "brief_guard: the brief must include at least $MIN_SKILL_READS `wkappbot skill read <id>` lines (the sector reads them first); nothing was sent."
        val refl = reflectionSkillFor(model) ?: return null
        if (namesSkillRead(brief, refl)) return null
        return "REFUSED[reflection-lock]: the brief for --model $model does not require the model's own reflection skill. " +
            "Add this line and send again: wkappbot skill read $refl (the dispatched model's own reflection); nothing was sent."
    }

    /**
     * The reflection lock across Agent.cmd calls of one caller (key = token owner + verified MCP session id, so two apps behind
     * the same connector token keep separate debts). A call whose brief leaves out the model's own reflection skill is refused
     * and leaves that skill owed: the next Agent.cmd call for the same reflection skill (its model) is refused with
     * REFUSED[reflection-lock] naming the exact skill id until a brief carries its `wkappbot skill read <id>` line. A call for
     * another model is judged by [guard] alone and never blocked by another model's debt. The first call owes nothing, and a
     * brief that carries the line passes at once and clears the debt. No environment variable or setting turns it off; only its
     * own map is shared state.
     */
    class ReflectionLock {
        private class Debt(val model: String, val skill: String)
        private val owedBy = ConcurrentHashMap<String, Debt>()

        /** Null when the brief may be sent; else the refusal text. [caller] is the owner key with the verified session id. */
        @Synchronized fun check(caller: String, model: String, brief: String): String? {
            val owed = owedBy[caller]
            val skill = reflectionSkillFor(model)
            if (owed != null && owed.skill == skill && !namesSkillRead(brief, owed.skill))
                return "REFUSED[reflection-lock]: the previous Agent.cmd brief for --model ${owed.model} did not require the model's own " +
                    "reflection skill. Add this line and send again: wkappbot skill read ${owed.skill} (the dispatched model's own reflection); nothing was sent."
            val refusal = guard(model, brief)
            if (refusal != null) {
                if (refusal.startsWith("REFUSED[reflection-lock]") && skill != null) owedBy[caller] = Debt(model, skill)
                return refusal
            }
            if (owed != null && owed.skill == skill) owedBy.remove(caller, owed)
            return null
        }

        /** The reflection skill id this caller still owes, or null. */
        @Synchronized fun owed(caller: String): String? = owedBy[caller]?.skill
    }

    /**
     * Where a brief goes: the phone's own local sector (`true`) or the paired-AI mailbox (`false`). A host that runs
     * [model] locally keeps it, except while it is not ready and a paired AI of the same name is connected — that
     * paired routing is never taken away. `--install` never reaches this decision (it is answered before routing).
     */
    fun useLocalSector(runsLocally: Boolean, localReady: Boolean, hasMatchingPairedPeer: Boolean): Boolean =
        runsLocally && !(!localReady && hasMatchingPairedPeer)

    /** The first peer whose name contains [model], never the caller itself. */
    fun pick(peers: List<AiMailbox.Peer>, model: String, selfId: String?): AiMailbox.Peer? =
        peers.firstOrNull { it.id != selfId && it.name.contains(model, ignoreCase = true) }

    /** Reads --file only from the app's own files folder (no path can leave it). */
    fun fileReader(filesDir: File): (String) -> String? = { name ->
        val f = File(filesDir, name.trimStart('/')).canonicalFile
        if (f.isFile && f.path.startsWith(filesDir.canonicalPath + File.separator) && f.length() < 64_000) f.readText() else null
    }
}
