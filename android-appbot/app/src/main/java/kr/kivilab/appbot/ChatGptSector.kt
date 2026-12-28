package kr.kivilab.appbot

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal interface ChatGptCommandRoad {
    fun check(argv: List<String>): String?
    /** Ends early when [stopped] becomes true. */
    fun run(argv: List<String>, stopped: () -> Boolean): String
}

internal interface ChatGptSectorNetwork : ChatGptNetwork {
    override fun openLines(request: ChatGptHttpRequest): ChatGptStatusLineReader
}

internal interface ChatGptStatusLineReader : ChatGptLineReader {
    val status: Int
}

internal class ChatGptSector(
    private val network: ChatGptSectorNetwork,
    private val tokens: ChatGptTokenStore,
    private val commands: ChatGptCommandRoad,
    private val model: String? = null
) {
    data class Result(
        val text: String,
        val turns: Int,
        val cancelled: Boolean = false
    )

    fun run(prompt: String, cancelled: () -> Boolean = { false }): Result {
        check(LOCK.compareAndSet(false, true)) {
            "a ChatGPT plan sector is already running"
        }
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + MAX_MILLIS
        val stopped = {
            cancelled() || System.currentTimeMillis() >= deadline
        }
        try {
            var token = tokens.load()
                ?: throw IllegalStateException("ChatGPT plan is not signed in")
            fun renew() {
                if (token.expiresAtMillis - System.currentTimeMillis() < REFRESH_MARGIN_MILLIS) {
                    token = ChatGptPlanAuth.refresh(network, token)
                    tokens.save(token)
                }
            }
            fun ended(turns: Int) = Result(if (cancelled()) "cancelled" else "time limit reached", turns, true)
            renew()
            val selectedModel = model ?: ChatGptResponses.firstListedModel(network, token.accessToken)
            val history = arrayListOf(
                JSONObject().put("role", "user").put("content", prompt)
            )
            for (turn in 1..MAX_TURNS) {
                if (stopped()) {
                    return ended(turn - 1)
                }
                renew()
                val stream = request(token, history, selectedModel, stopped) {
                    token = it
                    tokens.save(it)
                }
                if (!stream.completed) {
                    return ended(turn)
                }
                if (stream.calls.isEmpty()) {
                    return Result(stream.text, turn)
                }
                stream.outputItems.forEach { history += JSONObject(it.toString()) }
                for (call in stream.calls) {
                    if (stopped()) {
                        return ended(turn)
                    }
                    val output = runTool(call, stopped)
                    history += JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", call.callId)
                        .put("output", output)
                }
            }
            return Result("turn limit reached", MAX_TURNS)
        } finally {
            LOCK.set(false)
        }
    }

    private fun runTool(call: ChatGptToolCall, stopped: () -> Boolean): String {
        if (call.name != ChatGptResponses.TOOL_NAME) {
            return "refused: unknown tool"
        }
        val argv = try {
            val array = JSONObject(call.arguments).getJSONArray("argv")
            List(array.length()) { array.getString(it) }
        } catch (_: Exception) {
            return "refused: invalid run_command arguments"
        }
        return commands.check(argv) ?: commands.run(argv, stopped).take(MAX_TOOL_OUTPUT)
    }

    private fun request(
        token: ChatGptToken,
        history: List<JSONObject>,
        selectedModel: String,
        cancelled: () -> Boolean,
        refreshed: (ChatGptToken) -> Unit
    ): ChatGptStreamResult {
        var current = token
        repeat(2) { attempt ->
            val request = ChatGptHttpRequest(
                "POST",
                ChatGptResponses.ENDPOINT,
                mapOf(
                    "Authorization" to "Bearer ${current.accessToken}",
                    "Content-Type" to "application/json"
                ),
                ChatGptResponses.body(history, selectedModel)
            )
            val lines = network.openLines(request)
            if (lines.status == 401 && attempt == 0) {
                lines.close()
                current = ChatGptPlanAuth.refresh(network, current)
                refreshed(current)
                return@repeat
            }
            if (lines.status != 200) {
                val status = lines.status
                lines.close()
                if (status == 429) {
                    throw IllegalStateException(
                        "responses request failed with status 429: plan limit reached"
                    )
                }
                throw IllegalStateException("responses request failed with status $status")
            }
            return ChatGptResponses.read(lines, cancelled)
        }
        throw IllegalStateException("responses request failed with status 401")
    }

    companion object {
        const val MAX_TURNS = 40
        const val MAX_TOOL_OUTPUT = AgentDispatch.SECTOR_OUTPUT
        const val MAX_MILLIS = 10 * 60 * 1000L
        const val REFRESH_MARGIN_MILLIS = 60 * 1000L
        private val LOCK = AtomicBoolean(false)
    }
}
