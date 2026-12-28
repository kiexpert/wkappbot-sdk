package kr.kivilab.appbot

/**
 * A program python3 asks for, written as the one command text the gate judges and the shell then runs: what is judged
 * (folder, environment, input, every argument) is exactly what runs. No Android types, so the JVM unit tests run it.
 */
internal object ProcCommand {
    private val SAFE = Regex("[A-Za-z0-9_\\-./:=,@%+]+")
    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    /** The app's own launchers, as `sys.executable` names them: judged and run under the names the shell has for them. */
    private val LAUNCHERS = mapOf("libwkpython.so" to "python3", "libwknode_run.so" to "node")

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    private fun word(s: String, first: Boolean) = if (SAFE.matches(s) && !(first && '=' in s)) s else quote(s)

    /** Throws IllegalArgumentException with the reason for a request that cannot be written down faithfully. */
    fun build(argv: List<String>, cwd: String?, workDir: String, env: Map<String, String>, input: String?): String {
        require(argv.isNotEmpty() && argv[0].isNotEmpty()) { "no program was named" }
        require((argv + listOfNotNull(cwd, input) + env.values).none { '\u0000' in it }) { "a NUL character cannot be passed to a program" }
        for (key in env.keys) {
            require(NAME.matches(key)) { "not an environment variable name: $key" }
            // these load code or a file that the command text does not show
            require(!key.startsWith("LD_") && !key.startsWith("WK") && key != "BASH_ENV" && key != "ENV") {
                "the variable $key cannot be set for a program started on the phone"
            }
        }
        val name = argv[0].substringAfterLast('/')
        val script = argv.getOrNull(2)?.takeIf { argv.size == 3 && argv[1] == "-c" && (name == "sh" || name == "bash") }
        val words = listOf(LAUNCHERS[name] ?: argv[0]) + argv.drop(1)
        var body = script ?: words.mapIndexed { i, w -> word(w, i == 0) }.joinToString(" ")
        if (input != null) body = "printf %s ${quote(input)} | " + if (script != null) "{\n$body\n}" else body
        val before = buildString {
            if (cwd != null && cwd != workDir) append("cd -- ").append(word(cwd, false)).append(" || exit 127\n")
            for (key in env.keys.sorted()) append("export ").append(key).append('=').append(quote(env.getValue(key))).append('\n')
        }
        return before + body
    }
}
