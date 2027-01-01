package kr.kivilab.appbot

import java.io.File

/**
 * What each client session just did that changed the screen (in memory, newest last), and the flows saved from it
 * (one `.flow` file and one `.owner` file each). No Android types.
 */
internal class FlowBook(
    /** A keyed digest only this app can make; null when there is no key, and then no flow is kept or run. */
    private val seal: (String) -> String?,
    private val dir: () -> File?,
) {
    /** One successful changing call: its command words, or why it cannot be replayed. */
    data class Done(val words: List<String>?, val secret: Boolean = false, val why: String? = null, val label: String? = null)

    private val done = HashMap<String, ArrayDeque<Pair<Long, Done>>>()
    private val marks = HashMap<String, Pair<String, Long>>()
    private var seq = 0L

    @Synchronized fun add(session: String, call: Done) {
        val list = done.getOrPut(session) { ArrayDeque() }
        list.addLast(++seq to call)
        while (list.size > KEEP) list.removeFirst()
    }

    @Synchronized fun last(session: String, n: Int): List<Done> = done[session].orEmpty().toList().takeLast(n).map { it.second }

    @Synchronized fun record(session: String, name: String) { marks[session] = name to seq }

    /** Ends a recording: its name and what was done since. */
    @Synchronized fun stop(session: String): Pair<String, List<Done>>? {
        val (name, from) = marks.remove(session) ?: return null
        return name to done[session].orEmpty().filter { it.first > from }.map { it.second }
    }

    private fun file(name: String, ext: String): File? =
        if (NAME.matches(name)) dir()?.let { File(it, "$name.$ext") } else null

    /** The flow those calls make, with a blank for each thing typed into a password field. */
    fun flowOf(calls: List<Done>): FlowFormat.Flow {
        require(calls.isNotEmpty()) { "there is nothing to save yet: act on the screen first" }
        val blanks = mutableListOf<FlowFormat.Blank>()
        val steps = calls.mapIndexed { i, call ->
            val words = requireNotNull(call.words) { "call ${i + 1} cannot be replayed: ${call.why}" }
            val literal = words.map(FlowFormat::literal)
            val filled = if (!call.secret) literal else {
                val name = if (blanks.isEmpty()) "password" else "password${blanks.size + 1}"
                blanks.add(FlowFormat.Blank(name, true))
                literal.mapIndexed { at, word -> if (at == 3) "\${$name}" else word }
            }
            val name = words.getOrNull(2).orEmpty().substringAfter('#')
            val label = call.label ?: name // "" when the button has an id and nothing to read
            // most apps send with a button that says little, right after the text was typed
            val typedHere = calls.getOrNull(i - 1)?.words?.let {
                it.take(2) == listOf("a11y", "type") && it.getOrNull(2)?.substringBefore('#') == words.getOrNull(2)?.substringBefore('#')
            } == true
            val confirm = words.getOrNull(1) == "click" &&
                (FlowFormat.risky(name) || FlowFormat.risky(label) || typedHere && FlowFormat.unclear(label))
            FlowFormat.Step(filled, confirm = confirm)
        }
        return FlowFormat.Flow(blanks, steps)
    }

    /**
     * True when [owner] (a [CallerScope.key]) may see, run and replace what [holder] saved. A flow saved before flows were kept
     * per app holds the bare owner key in its sealed owner file: it is left as it is, and stays any app's of that token until the
     * same name is saved again, which makes it that app's.
     */
    fun mine(holder: String?, owner: String) = holder == owner || holder == owner.substringBefore('/')

    @Synchronized fun save(name: String, owner: String, flow: FlowFormat.Flow) {
        val text = requireNotNull(file(name, "flow")) { "a flow name is 1 to 40 letters, digits, _ or -" }
        // a flow outlives its session, so a client that named nothing could never reach its own again, and would hold the name
        require(owner.count { it == '/' } < 2) { NAMELESS }
        val holder = owner(name)
        require(holder == null || mine(holder, owner)) { "a flow of that name belongs to another client" }
        val mark = requireNotNull(sealOf(name, owner, FlowFormat.write(flow))) { NO_KEY }
        text.parentFile?.mkdirs()
        text.writeText(FlowFormat.write(flow))
        file(name, "owner")!!.writeText(owner + "\n" + mark)
    }

    private fun sealOf(name: String, owner: String, text: String) = seal("$name\n$owner\n$text")?.takeIf { it.isNotEmpty() }

    /** True when the file is not the one `flow save` wrote here, so its steps must not run. */
    fun changed(name: String): Boolean {
        val kept = file(name, "owner")?.takeIf { it.isFile }?.readText()?.split('\n', limit = 2) ?: return true
        val expected = sealOf(name, kept[0], text(name).orEmpty()) ?: return true
        return kept.getOrNull(1) != expected
    }

    fun text(name: String): String? = file(name, "flow")?.takeIf { it.isFile }?.readText()
    fun owner(name: String): String? = file(name, "owner")?.takeIf { it.isFile }?.readText()?.substringBefore('\n')
    fun names(owner: String): List<String> = dir()?.listFiles { f -> f.name.endsWith(".flow") }.orEmpty()
        .map { it.name.removeSuffix(".flow") }.filter { mine(owner(it), owner) }.sorted()

    fun remove(name: String) {
        file(name, "flow")?.delete()
        file(name, "owner")?.delete()
    }

    /** True when this phone gives no key: a flow then cannot be told from a file someone else wrote. */
    fun keyless(): Boolean = seal("flows").isNullOrEmpty()

    private companion object {
        const val NO_KEY = "flows cannot be kept on this phone: it gives no key to seal them with"
        const val NAMELESS = "this client named nothing, so a flow could not be kept for it: send clientInfo.name at initialize"
        const val KEEP = 50
        val NAME = Regex("[A-Za-z0-9_-]{1,40}")
    }
}
