package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The dispatcher's side of recorded flows: notes what each call did, keeps what was typed into a password field out of
 * the log, and answers the `flow` verbs. No Android types.
 */
internal class FlowDispatch(private val backend: McpBackend) {
    private val book = FlowBook { backend.flowDir() }
    val runner = FlowRunner(book)
    private val replaying = ThreadLocal<Boolean>()

    private fun argvOf(args: JSONObject): List<String> = (args.opt("args") as? JSONArray)
        ?.takeIf { a -> (0 until a.length()).all { a.opt(it) is String } }?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

    fun isFlowCall(name: String, args: JSONObject) = name == "wkappbot_cli" && argvOf(args).firstOrNull() == "flow"

    fun command(args: JSONObject, owner: String, session: String, host: FlowRunner.Host): JSONObject {
        val argv = argvOf(args)
        return runner.command(argv, owner, session) {
            object : FlowRunner.Host by host {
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
    }

    /** What a call about to run aims at; asked before it runs, since the target is often gone afterwards. */
    fun aim(name: String, args: JSONObject): JSONObject? {
        val argv = if (name == "wkappbot_cli") argvOf(args) else emptyList()
        if (name !in FlowSteps.TARGETED && !FlowSteps.cliTargeted(argv)) return null
        return backend.flowDescribe(name, args, argv)
    }

    fun note(session: String, name: String, args: JSONObject, aim: JSONObject?, result: JSONObject) {
        if (replaying.get() == true || result.optBoolean("isError")) return
        val argv = if (name == "wkappbot_cli") argvOf(args) else emptyList()
        FlowSteps.of(name, args, argv, aim)?.let { book.add(session, it) }
    }

    /**
     * The request as it may be written to a log: text aimed at a password field and the values given to `flow run`
     * are taken out. The request that runs is untouched.
     */
    fun forLog(request: JSONObject): JSONObject {
        if (request.optString("method") != "tools/call") return request
        val params = request.optJSONObject("params") ?: return request
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: return request
        val argv = if (name == "wkappbot_cli") argvOf(args) else emptyList()
        val safe: JSONObject = when {
            argv.take(2) == listOf("flow", "run") -> JSONObject(args.toString()).put("args",
                JSONArray(argv.map { if ('=' in it) it.substringBefore('=') + "=***" else it }))
            name == "a11y_type" && backend.flowDescribe(name, args, argv)?.optBoolean("password") == true ->
                JSONObject(args.toString()).put("text", "***")
            argv.size >= 4 && argv[0] == "a11y" && argv[1] == "type" && FlowSteps.cliTargeted(argv) &&
                backend.flowDescribe(name, args, argv)?.optBoolean("password") == true ->
                JSONObject(args.toString()).put("args", JSONArray(argv.take(3) + "***"))
            else -> return request
        }
        return JSONObject(request.toString()).also { it.getJSONObject("params").put("arguments", safe) }
    }
}
