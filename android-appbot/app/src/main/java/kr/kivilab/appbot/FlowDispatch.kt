package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The dispatcher's side of recorded flows: notes what each call did, keeps what was typed into a password field out of
 * the log, and answers the `flow` verbs. No Android types.
 */
internal class FlowDispatch(private val backend: McpBackend) {
    private val book = FlowBook({ backend.flowSeal(it) }) { backend.flowDir() }
    val runner = FlowRunner(book)
    private val replaying = ThreadLocal<Boolean>()
    private val blanks = ThreadLocal<List<String>>() // the secret values of the run on this thread

    private fun argvOf(args: JSONObject): List<String> = (args.opt("args") as? JSONArray)
        ?.takeIf { a -> (0 until a.length()).all { a.opt(it) is String } }?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

    fun isFlowCall(name: String, args: JSONObject) = name == "wkappbot_cli" && argvOf(args).firstOrNull() == "flow"

    fun command(args: JSONObject, owner: String, session: String, host: FlowRunner.Host): JSONObject {
        val argv = argvOf(args)
        return try {
            runner.command(argv, owner, session) {
            object : FlowRunner.Host by host {
                override fun secrets(values: List<String>) = blanks.set(values)

                override fun run(words: List<String>): Pair<String, Boolean> {
                    replaying.set(true)
                    try {
                        return host.run(words)
                    } finally {
                        replaying.remove()
                    }
                }
            }
            }
        } finally {
            blanks.remove()
        }
    }

    /** What a call about to run aims at; asked before it runs, since the target is often gone afterwards. */
    fun aim(name: String, args: JSONObject): JSONObject? {
        val argv = if (name == "wkappbot_cli") argvOf(args) else emptyList()
        if (name !in FlowSteps.TARGETED && !FlowSteps.cliTargeted(argv) && !FlowSteps.browserTyping(name, argv)) return null
        return backend.flowDescribe(name, args, argv)
    }

    fun note(session: String, name: String, args: JSONObject, aim: JSONObject?, result: JSONObject) {
        if (replaying.get() == true || result.optBoolean("isError")) return
        val argv = if (name == "wkappbot_cli") argvOf(args) else emptyList()
        FlowSteps.of(name, args, argv, aim)?.let { book.add(session, it) }
    }

    /** A request as it may be written to a log, and the values taken out of it. The request that runs is untouched. */
    class Logged(
        val request: JSONObject,
        /** What was taken out; the recorder keeps it out of everything written after. */
        val secrets: List<String>,
        /** A typing call, secret or not, answers with the screen's changes, which hold what was in the field before. */
        private val typing: Boolean = false,
        /** What the record keeps of the request; [request] is what the harness judges. They differ for a shell command. */
        val record: JSONObject = request,
    ) {
        /** The answer as it may be written to a log; the caller's own answer is never touched, and this never throws. */
        fun reply(reply: JSONObject?): JSONObject? = when {
            reply == null -> null
            typing -> hidden(reply)
            secrets.isEmpty() -> reply
            else -> runCatching { hide(reply) as JSONObject }.getOrElse { hidden(reply) }
        }

        private fun hidden(reply: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", reply.opt("id")).put("result", JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "answer hidden")))
            .put("isError", reply.optJSONObject("result")?.optBoolean("isError") == true))

        // only string values are changed: keys, numbers and the answer's own `type` marks stay as they are
        private fun hide(value: Any?): Any? = when (value) {
            is JSONObject -> JSONObject().also { out ->
                value.keys().forEach { key -> out.put(key, if (key == "type" || key == "jsonrpc") value.get(key) else hide(value.get(key))) }
            }
            is JSONArray -> JSONArray().also { out -> for (i in 0 until value.length()) out.put(hide(value.get(i))) }
            is String -> secrets.fold(value) { text, secret -> text.replace(secret, "***") }
            else -> value
        }
    }

    /** Takes out text for a secret field, text that looks like a key, and the values given to `flow run`. */
    fun forLog(request: JSONObject): Logged {
        val kept = Logged(request, emptyList())
        if (request.optString("method") != "tools/call") return kept
        val params = request.optJSONObject("params") ?: return kept
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: return kept
        // read the command line the way the tool reads it (one string, or numbers in the array, run too)
        val argv = if (name == "wkappbot_cli") McpArgs.argvOf(args.opt("args")) else emptyList()
        fun with(safe: JSONObject, secrets: List<String>, typing: Boolean = false) =
            Logged(JSONObject(request.toString()).also { it.getJSONObject("params").put("arguments", safe) }, secrets, typing)
        // media_pcm_probe: the harness judges the real arguments, the record never holds the path (feature on or off alike)
        if (name.equals(PcmProbePolicy.TOOL, ignoreCase = true)) return Logged(request, PcmProbePolicy.privateTexts(args),
            record = with(PcmProbePolicy.recordedArgs(args), emptyList()).request)
        PcmProbePolicy.commandWords(argv)?.let { words ->
            val safe = JSONObject().put("args", JSONArray(listOf(PcmProbePolicy.TOOL, PcmProbePolicy.PATH_NOT_RECORDED)))
            return Logged(request, words.filter { it.length >= 4 }, typing = true, record = with(safe, emptyList()).request)
        }
        if (argv.take(2) == listOf("flow", "run")) return with(JSONObject(args.toString()).put("args",
            JSONArray(argv.map { if ('=' in it) it.substringBefore('=') + "=***" else it })),
            argv.filter { '=' in it }.map { it.substringAfter('=') }.filter { it.length >= 4 })
        if (argv.firstOrNull()?.lowercase() in setOf("sh", "exec")) {
            // the judge keeps the whole command (the rest of it has to be judged); only the record loses the typed words
            val raw = args.opt("args")
            val (safeLine, words) = FlowSteps.hideInCommand(if (raw is JSONArray) argv.drop(1).joinToString(" ") else raw.toString())
            if (words.isEmpty()) return kept
            val safe = JSONObject(args.toString()).put("args", if (raw is JSONArray) JSONArray(listOf(argv[0], safeLine)) else safeLine)
            val record = JSONObject(request.toString()).also { it.getJSONObject("params").put("arguments", safe) }
            return Logged(request, words.filter { it.length >= 4 }, record = record)
        }
        val text = FlowSteps.typed(name, args, argv) ?: return kept
        // whatever is typed now, the answer can show what was typed before: no typing call's answer is logged
        val plain = Logged(request, emptyList(), typing = true)
        if (text.isEmpty()) return plain
        val replayed = blanks.get().orEmpty().any { it in text }
        if (!replayed && !FlowSteps.secret(backend.flowDescribe(name, args, argv), text)) return plain
        val safe = JSONObject(args.toString())
        val at = FlowSteps.typedAt(argv).toSet()
        if (argv.isEmpty()) safe.put("text", "***") else safe.put("args", JSONArray(argv.mapIndexed { i, word -> if (i in at) "***" else word }))
        return with(safe, listOf(text).filter { it.length >= 4 }, typing = true)
    }
}
