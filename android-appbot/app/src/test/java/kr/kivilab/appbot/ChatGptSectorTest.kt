package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGptSectorTest {
    @Test
    fun twoCallsPreserveItemsAndRefusalNeverRuns() {
        val network = SectorNetwork(listOf(
            stream(
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"run_command\",\"arguments\":\"{\\\"argv\\\":[\\\"refused\\\"]}\"}}",
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c2\",\"name\":\"run_command\",\"arguments\":\"{\\\"argv\\\":[\\\"allowed\\\"]}\"}}",
                "data: {\"type\":\"response.completed\"}"
            ),
            stream(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"done\"}",
                "data: {\"type\":\"response.completed\"}"
            )
        ))
        val commands = Commands()
        val result = ChatGptSector(network, Store(), commands, "model").run("prompt")
        assertEquals("done", result.text)
        assertEquals(1, commands.runs)
        assertEquals(2, network.requests.size)
        assertTrue(network.requests[1].body.contains("function_call_output"))
    }

    @Test
    fun firstUnauthorizedRefreshesOnceAndSavesBeforeRetry() {
        val network = SectorNetwork(listOf(
            stream(status = 401),
            response(
                200,
                "{\"access_token\":\"new\",\"refresh_token\":\"refresh\",\"scope\":\"chatgpt.tokens.use.direct\"}"
            ),
            stream(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}",
                "data: {\"type\":\"response.completed\"}"
            )
        ))
        val store = Store()
        val result = ChatGptSector(network, store, Commands(), "model").run("prompt")
        assertEquals("ok", result.text)
        assertEquals("new", store.saved!!.accessToken)
        assertEquals(3, network.requests.size)
    }

    @Test
    fun fortyToolTurnsStopAtTurnLimit() {
        val responses = MutableList(40) {
            stream(
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c$it\",\"name\":\"run_command\",\"arguments\":\"{\\\"argv\\\":[\\\"ok\\\"]}\"}}",
                "data: {\"type\":\"response.completed\"}"
            )
        }
        val result = ChatGptSector(
            SectorNetwork(responses),
            Store(),
            Commands(),
            "model"
        ).run("prompt")
        assertEquals("turn limit reached", result.text)
        assertEquals(40, result.turns)
    }

    @Test
    fun cancellingBetweenTwoCallsLeavesTheSecondUndone() {
        fun call(id: String, name: String = "run_command") =
            "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"$id\",\"name\":\"$name\",\"arguments\":\"{\\\"argv\\\":[\\\"ok\\\"]}\"}}"
        val done = "data: {\"type\":\"response.completed\"}"
        val commands = Commands()
        var cancelled = false
        commands.onRun = { cancelled = true }
        val result = ChatGptSector(SectorNetwork(listOf(stream(call("a"), call("b"), done))), Store(), commands, "model")
            .run("prompt") { cancelled }
        assertTrue(result.cancelled)
        assertEquals("cancelled", result.text)
        assertEquals(1, commands.runs)

        val other = Commands()
        val network = SectorNetwork(listOf(stream(call("a", "delete_all"), done), stream(done)))
        ChatGptSector(network, Store(), other, "model").run("prompt")
        assertEquals(0, other.runs)
        assertTrue(network.requests[1].body.contains("refused: unknown tool"))
    }

    private class Store : ChatGptTokenStore {
        var saved: ChatGptToken? = null
        override fun load() = saved ?: ChatGptToken(
            "client",
            "access",
            "refresh",
            "",
            System.currentTimeMillis() + 600_000,
            setOf(ChatGptPlanAuth.REQUIRED_SCOPE)
        )
        override fun save(token: ChatGptToken) {
            saved = token
        }
    }

    private class Commands : ChatGptCommandRoad {
        var runs = 0
        var onRun = {}
        override fun check(argv: List<String>): String? =
            if (argv.firstOrNull() == "refused") "refused by test gate" else null
        override fun run(argv: List<String>, stopped: () -> Boolean): String {
            runs += 1
            onRun()
            return "ran"
        }
    }

    private class SectorNetwork(
        items: List<ChatGptHttpResponse>
    ) : ChatGptSectorNetwork {
        private val queued = items.toMutableList()
        val requests = ArrayList<ChatGptHttpRequest>()
        override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
            requests += request
            return queued.removeAt(0)
        }
        override fun openLines(request: ChatGptHttpRequest): ChatGptStatusLineReader {
            requests += request
            val response = queued.removeAt(0)
            return Lines(response.status, response.body.lines())
        }
    }

    private class Lines(
        override val status: Int,
        private val values: List<String>
    ) : ChatGptStatusLineReader {
        private var index = 0
        override fun readLine() = values.getOrNull(index++)
        override fun close() {}
    }

    companion object {
        private fun response(status: Int, body: String) =
            ChatGptHttpResponse(status, emptyMap(), body)
        private fun stream(vararg lines: String) =
            response(200, lines.joinToString("\n"))
        private fun stream(status: Int) = response(status, "")
    }
}
