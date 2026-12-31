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
        /** The package in front; null when unknown. */
        fun front(): String? = null
        /** What the button or element a click step is about to press reads now; null when unknown. */
        fun label(words: List<String>): String? = null
        /** Told the secret values of a run before its first step. */
        fun secrets(values: List<String>) {}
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
                    !book.mine(book.owner(name), owner) -> no("flow $name belongs to another client, and the owner has given no consent for this one")
                    verb == "show" -> ok().put("text", text)
                    verb == "rm" -> ok().also { book.remove(name) }.put("removed", name)
                    book.keyless() -> no("flows cannot be run on this phone: it gives no key to check them with")
                    book.changed(name) -> no("flow $name was changed outside flow save, so it is not run: rm it and save it again")
                    else -> run(FlowFormat.parse(text), args.drop(3), host)
                }
            }
            else -> no("usage: flow save NAME --last N | record NAME | stop | run NAME [name=value] [--from N] [--wait SECONDS] [--dry-run] [--confirm N|all] | list | show NAME | rm NAME")
        }
    } catch (e: IllegalArgumentException) {
        no(e.message ?: "that flow cannot be used")
    }

    /** The only commands a flow replays; anything else refuses the whole run. */
    private fun allowed(words: List<String>) = words.size >= 3 && when (words[0]) {
        "a11y" -> words[1] in setOf("click", "type", "scroll-to") && FlowSteps.target(words[2]) != null
        "app" -> words[1] == "launch"
        "browser" -> words[1] in setOf("open", "click", "type")
        else -> false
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
        val unknown = values.keys.filter { key -> flow.blanks.none { it.name == key } }
        require(unknown.isEmpty()) { "the flow has no blank called ${unknown.joinToString(", ")}" }
        require(values.values.none { it.startsWith("@") }) { "a value from a file (name=@file) is not read on the phone" }
        val todo = flow.steps.drop(from - 1)
        val missing = todo.flatMap(FlowFormat::blanksOf).distinct().filter { it !in values }
        if (dry) return ok().put("dryRun", true).put("steps", JSONArray(todo.map { it.words.joinToString(" ") }))
            .put("needs", JSONArray(missing))
        require(missing.isEmpty()) { "give a value for: ${missing.joinToString(", ")} (as name=value)" }
        val filled = todo.map { FlowFormat.phoneWords(FlowFormat.fill(it, values)) } // every value is judged before anything runs
        filled.forEachIndexed { index, words ->
            require(allowed(words)) { "step ${from + index} is not a step the phone replays: ${todo[index].words.joinToString(" ")}" }
        }
        fun yes(number: Int) = confirm == "all" || confirm == number.toString()
        fun asks(index: Int) = todo[index].confirm ||
            filled[index][1] == "click" && FlowFormat.risky(filled[index].getOrNull(2).orEmpty().substringAfter('#'))
        todo.forEachIndexed { index, step ->
            val number = from + index
            require(!asks(index) || confirm == "all" || confirm == number.toString()) {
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
            val secrets = flow.blanks.filter { it.secret }.mapNotNull { values[it.name] }.filter { it.isNotEmpty() }
            device.secrets(secrets)
            fun hide(text: String) = secrets.fold(text) { out, s -> out.replace(s, "***") }
            var ran = 0
            var seen: String? = null // the package in front after the flow's last step on the phone
            todo.forEachIndexed { index, step ->
                val number = from + index
                val words = filled[index]
                fun stop(why: String, found: String? = null, resume: Int = number) = JSONObject().put("ok", false).put("step", number)
                    .put("error", why).put("line", step.words.joinToString(" ")).put("expected", step.words.getOrNull(2).orEmpty())
                    .put("found", found ?: JSONObject.NULL).put("ran", ran)
                    .put("resume", "put the screen right, then run with --from $resume")
                if (cancelled) return stop("stopped by the owner")
                if (device.locked()) return stop("the screen is locked")
                val timeout = (step.timeoutSec ?: wait).coerceIn(1, 120) * 1000L
                val pkg = FlowSteps.target(words.getOrNull(2).orEmpty())?.first
                // another app in front that no step asked for is the owner using the phone
                fun moved(): String? = if (pkg == null || seen == null) null else
                    device.front()?.takeIf { it != seen && it != pkg }
                val until = System.nanoTime() + timeout * 1_000_000
                while (true) {
                    moved()?.let { return stop("$it came to the front") }
                    // wait in slices only while there is a front package to watch
                    val watch = pkg != null && seen != null
                    val left = if (watch) ((until - System.nanoTime()) / 1_000_000).coerceIn(0, 500) else timeout
                    val there = device.awaitTarget(words, left) ?: break
                    if (cancelled) return stop("stopped by the owner")
                    if (!watch || System.nanoTime() >= until) return stop("the target is not on the screen", hide(there))
                    Thread.sleep(50)
                }
                moved()?.let { return stop("$it came to the front") }
                if (pkg != null && "--launch" !in words) device.front()?.takeIf { it != pkg }?.let { return stop("$it came to the front") }
                // the button may read differently from the day it was recorded
                if (words[1] == "click" && !yes(number)) device.label(words)?.let { now ->
                    val typed = pkg != null && number > 1 && flow.steps[number - 2].words.let {
                        it.take(2) == listOf("a11y", "type") && FlowSteps.target(it.getOrNull(2).orEmpty())?.first == pkg
                    }
                    if (FlowFormat.risky(now) || typed && FlowFormat.unclear(now))
                        return stop("it now reads \"$now\", which needs a yes: run again with --from $number --confirm $number")
                }
                if (cancelled) return stop("stopped by the owner")
                if (device.locked()) return stop("the screen is locked")
                var answer = device.run(words)
                // a page element can appear after its page: the browser says so, and is asked again until the time is up
                val end = System.nanoTime() + timeout * 1_000_000
                while (answer.second && words.first() == "browser" && "no element matches" in answer.first && System.nanoTime() < end) {
                    Thread.sleep(300)
                    answer = device.run(words)
                }
                if (answer.second) return stop("the step failed", hide(answer.first).take(400))
                val said = runCatching { JSONObject(answer.first) }.getOrNull()
                if (words.getOrNull(1) == "click" && words.first() == "a11y" && said?.optBoolean("changed", true) == false)
                    return if (!asks(index)) stop("the screen did not react to the click")
                    else stop("it was pressed but the screen did not change: look before going on", resume = number + 1)
                ran++
                seen = if (pkg == null) null else device.front()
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
