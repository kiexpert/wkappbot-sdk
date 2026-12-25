package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `flow` verbs. A step is run by the caller's own tool call ([Host.run]), so it passes the same gate, harness, log
 * and ownership checks as when typed by hand. No model is involved. No Android types.
 */
internal class FlowRunner(private val book: FlowBook) {
    interface Host {
        /** Runs one command as the calling client; the answer text and whether it is an error. */
        fun run(words: List<String>): Pair<String, Boolean>
        fun started() {}
        fun locked(): Boolean
        /** Waits for a step's target; null when it is there, else what is on the screen instead. */
        fun awaitTarget(words: List<String>, timeoutMs: Long): String?
    }

    @Volatile var running = false
        private set
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    private fun ok() = JSONObject().put("ok", true)
    private fun no(why: String) = JSONObject().put("ok", false).put("error", why)

    fun command(args: List<String>, owner: String, session: String, host: () -> Host): JSONObject = try {
        val verb = args.getOrNull(1).orEmpty()
        val name = args.getOrNull(2).orEmpty()
        when (verb) {
            "save" -> {
                val at = args.indexOf("--last")
                val n = args.getOrNull(at + 1)?.toIntOrNull()
                if (at < 0 || n == null || n < 1) no("usage: flow save NAME --last N") else save(name, owner, book.last(session, n))
            }
            "record" -> ok().also { book.record(session, name) }.put("recording", name)
            "stop" -> book.stop(session)?.let { save(it.first, owner, it.second) } ?: no("nothing is being recorded")
            "list" -> ok().put("flows", JSONArray(book.names(owner)))
            "show", "rm", "run" -> {
                val text = book.text(name)
                when {
                    text == null -> no("no flow is called $name")
                    book.owner(name) != owner -> no("flow $name belongs to another client, and the owner has given no consent for this one")
                    verb == "show" -> ok().put("text", text)
                    verb == "rm" -> ok().also { book.remove(name) }.put("removed", name)
                    else -> run(FlowFormat.parse(text), args.drop(3), host)
                }
            }
            else -> no("usage: flow save NAME --last N | record NAME | stop | run NAME [name=value] [--from N] [--wait SECONDS] [--dry-run] [--confirm N|all] | list | show NAME | rm NAME")
        }
    } catch (e: IllegalArgumentException) {
        no(e.message ?: "that flow cannot be used")
    }

    private fun save(name: String, owner: String, calls: List<FlowBook.Done>): JSONObject {
        val flow = book.flowOf(calls)
        book.save(name, owner, flow)
        return ok().put("flow", name).put("steps", flow.steps.size).put("blanks", JSONArray(flow.blanks.map { it.name }))
    }

    private fun run(flow: FlowFormat.Flow, options: List<String>, host: () -> Host): JSONObject {
        var from = 1
        var dry = false
        var confirm = ""
        var wait = 10
        val values = HashMap<String, String>()
        var i = 0
        while (i < options.size) {
            val o = options[i]
            when {
                o == "--dry-run" -> dry = true
                o == "--from" -> from = options.getOrNull(++i)?.toIntOrNull() ?: throw IllegalArgumentException("--from takes a step number")
                o == "--wait" -> wait = options.getOrNull(++i)?.toIntOrNull() ?: throw IllegalArgumentException("--wait takes seconds")
                o == "--confirm" -> confirm = options.getOrNull(++i) ?: throw IllegalArgumentException("--confirm takes a step number or all")
                '=' in o && !o.startsWith("--") -> values[o.substringBefore('=')] = o.substringAfter('=')
                else -> throw IllegalArgumentException("unknown option $o")
            }
            i++
        }
        require(from in 1..flow.steps.size) { "the flow has ${flow.steps.size} steps" }
        val todo = flow.steps.drop(from - 1)
        val missing = todo.flatMap(FlowFormat::blanksOf).distinct().filter { it !in values }
        if (dry) return ok().put("dryRun", true).put("steps", JSONArray(todo.map { it.words.joinToString(" ") }))
            .put("needs", JSONArray(missing))
        require(missing.isEmpty()) { "give a value for: ${missing.joinToString(", ")} (as name=value)" }
        val filled = todo.map { FlowFormat.fill(it, values) } // every value is judged before anything runs
        todo.forEachIndexed { index, step ->
            val number = from + index
            require(!step.confirm || confirm == "all" || confirm == number.toString()) {
                "step $number (${step.words.joinToString(" ")}) needs a yes: run again with --confirm $number (nothing was run)"
            }
        }
        synchronized(this) {
            require(!running) { "another flow is running" }
            running = true
            cancelled = false
            current = this
        }
        try {
            val device = host()
            device.started()
            var ran = 0
            todo.forEachIndexed { index, step ->
                val number = from + index
                val words = filled[index]
                fun stop(why: String, found: String? = null) = JSONObject().put("ok", false).put("step", number)
                    .put("error", why).put("line", step.words.joinToString(" ")).put("expected", step.words.getOrNull(2).orEmpty())
                    .put("found", found ?: JSONObject.NULL).put("ran", ran)
                    .put("resume", "put the screen right, then run with --from $number")
                if (cancelled) return stop("stopped by the owner")
                if (device.locked()) return stop("the screen is locked")
                val timeout = (step.timeoutSec ?: wait).coerceIn(1, 120) * 1000L
                device.awaitTarget(words, timeout)?.let { return stop("the target is not on the screen", it) }
                if (cancelled) return stop("stopped by the owner")
                if (device.locked()) return stop("the screen is locked")
                var answer = device.run(words)
                // a page element can appear after its page: the browser says so, and is asked again until the time is up
                val end = System.nanoTime() + timeout * 1_000_000
                while (answer.second && words.first() == "browser" && "no element matches" in answer.first && System.nanoTime() < end) {
                    Thread.sleep(300)
                    answer = device.run(words)
                }
                if (answer.second) return stop("the step failed", answer.first.take(400))
                val said = runCatching { JSONObject(answer.first) }.getOrNull()
                if (words.getOrNull(1) == "click" && words.first() == "a11y" && said?.optBoolean("changed", true) == false)
                    return stop("the screen did not react to the click")
                ran++
            }
            return ok().put("ran", ran)
        } finally {
            running = false
            current = null
        }
    }

    companion object {
        /** The runner with a flow on its way, for the notification's stop button. */
        @Volatile var current: FlowRunner? = null
            private set
    }
}
