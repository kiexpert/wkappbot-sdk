package kr.kivilab.appbot

import java.io.File

/**
 * `wkappbot_cli exec Agent.cmd --model M --file BRIEF` (or the core verb `agent`) on the phone: no model CLI runs here. The brief is
 * delivered to a paired, subscribed AI chosen by --model (kind sector_task), a sector id comes back at once, and the answer returns
 * through ai_recv. The same front door runs first: the device locks (McpActionGate) and the brief guard (three skill reads).
 */
internal object AgentDispatch {
    const val MIN_SKILL_READS = 3
    /** What one command of a local sector may return, and the budget asked for it: a skill read cut on the way never counts as read. */
    const val SECTOR_OUTPUT = 60_000
    private val skillRead = Regex("""(?m)\bskill\s+read\s+\S+""")

    /** [newLogin]: `--new-login`, a fresh ChatGPT-plan sign-in address (the waiting one is closed); off unless asked. */
    class Request(val model: String, val brief: String, val newLogin: Boolean = false)
    sealed class Parsed { class Ok(val request: Request) : Parsed(); class Error(val code: String, val message: String) : Parsed() }

    fun matches(argv: List<String>): Boolean =
        argv.firstOrNull()?.lowercase() == "agent" ||
            (argv.firstOrNull()?.lowercase() == "exec" && argv.getOrNull(1)?.substringAfterLast('/')?.lowercase()?.let { it == "agent.cmd" || it == "agent" } == true)

    /** True for a sector call sent as ONE string: it would be split on whitespace, which breaks the brief. */
    fun sentAsString(rawArgs: Any?): Boolean = rawArgs is String && matches(McpArgs.argvOf(rawArgs))

    /** [readFile] resolves --file (the app reads it from its own files folder only). */
    fun parse(argv: List<String>, readFile: (String) -> String?): Parsed {
        val rest = if (argv.firstOrNull()?.lowercase() == "agent") argv.drop(1) else argv.drop(2)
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

    /** Brief guard: a sector must show it read its skills first. */
    fun guard(brief: String): String? =
        if (skillRead.findAll(brief).count() >= MIN_SKILL_READS) null
        else "brief_guard: the brief must include at least $MIN_SKILL_READS `wkappbot skill read <id>` lines (the sector reads them first); nothing was sent."

    /** The first peer whose name contains [model], never the caller itself. */
    fun pick(peers: List<AiMailbox.Peer>, model: String, selfId: String?): AiMailbox.Peer? =
        peers.firstOrNull { it.id != selfId && it.name.contains(model, ignoreCase = true) }

    /** Reads --file only from the app's own files folder (no path can leave it). */
    fun fileReader(filesDir: File): (String) -> String? = { name ->
        val f = File(filesDir, name.trimStart('/')).canonicalFile
        if (f.isFile && f.path.startsWith(filesDir.canonicalPath + File.separator) && f.length() < 64_000) f.readText() else null
    }
}
