package kr.kivilab.appbot

/**
 * What a ChatGPT plan sector may ask for: reading skills and reading GitHub. Every other command stays closed, because what a sector reads
 * leaves the phone: no screen, no dictation, no files, no mailbox, no program, and no second sector. An allowed command still meets the
 * app's own locks and harness in [cli].
 */
internal class ChatGptCommands(private val cli: SectorCli) : ChatGptCommandRoad {
    override fun check(argv: List<String>): String? {
        if (argv.isEmpty()) return "refused: empty command"
        if (OPEN.any { argv.size >= it.size && argv.subList(0, it.size) == it }) return null
        return "refused: this sector may run only: " + OPEN.joinToString("; ") { it.joinToString(" ") }
    }

    override fun run(argv: List<String>, stopped: () -> Boolean): String {
        check(argv)?.let { return it }
        if (stopped()) return "refused: the sector was stopped"
        val (text, failed) = cli(argv)
        return if (failed) "failed: $text" else text
    }

    companion object {
        val OPEN = listOf(
            listOf("skill", "read"), listOf("skill", "search"), listOf("skill", "list"),
            listOf("git", "read"), listOf("git", "pr", "search"), listOf("git", "actions", "status"),
            listOf("version")
        )
    }
}
