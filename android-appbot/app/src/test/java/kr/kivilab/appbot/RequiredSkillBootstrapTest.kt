package kr.kivilab.appbot

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.RequiredSkillBootstrap.ToolCall
import kr.kivilab.appbot.RequiredSkillOnLoad.Manifest
import kr.kivilab.appbot.RequiredSkillOnLoad.VerifiedSession

class RequiredSkillBootstrapTest {
    private val a = VerifiedSession("owner", "verified-a")
    private val b = VerifiedSession("owner", "verified-b")
    private val one = "fixture/one"
    private val two = "fixture/two"
    private val gate = RequiredSkillOnLoad().apply { installManifest(Manifest.fromConfig("v1", listOf(one, two))) }
    private val bodies = mutableMapOf(one to "Step one\nStep two\nEnd.", two to "Other full text.")
    private val fetches = mutableListOf<String>()
    private val catalog = object : RequiredSkillBootstrap.LocalCatalog {
        override fun fullText(id: String): String? { fetches.add(id); return bodies[id] }
        override fun search(query: List<String>) = "Found " + query.joinToString(" ")
    }
    private val adapter = RequiredSkillBootstrap(gate, catalog, enabled = true)
    private val read = ToolCall("saf_read")
    private val write = ToolCall("saf_write")

    private fun skill(id: String) = ToolCall("wkappbot_cli", listOf("skill", "read", id))

    private fun send(tool: ToolCall, session: VerifiedSession? = a, complete: Boolean = true): JSONObject? {
        val stream = ByteArrayOutputStream()
        val handled = adapter.dispatch(session, tool) { result ->
            stream.write(result.toString().toByteArray(Charsets.UTF_8))
            stream.flush()
            complete
        }
        assertEquals(handled, stream.size() > 0)
        return if (handled) JSONObject(stream.toString("UTF-8")) else null
    }

    private fun reason(result: JSONObject?) =
        result!!.getJSONObject("structuredContent").getString("reason")

    private fun content(result: JSONObject?) =
        result!!.getJSONArray("content").getJSONObject(0).getString("text")

    @Test fun disabledDefaultNeverInterceptsOrFetches() {
        val disabled = RequiredSkillBootstrap(gate, catalog)
        assertFalse(disabled.dispatch(a, read) { fail("unexpected result"); false })
        assertFalse(disabled.dispatch(a, skill(one)) { fail("unexpected result"); false })
        assertTrue(fetches.isEmpty())
    }

    @Test fun ordinaryReadAndWriteUnlockOnlyAfterBothFullWireResponses() {
        assertEquals("required_skills_not_read", reason(send(read)))
        assertEquals("required_skills_not_read", reason(send(write)))
        assertEquals(bodies[one], content(send(skill(one))))
        assertEquals("required_skills_not_read", reason(send(read)))
        assertEquals("required_skills_not_read", reason(send(write)))
        assertEquals(bodies[two], content(send(skill(two))))
        assertNull(send(read))
        assertNull(send(write))
        assertEquals("required_skills_not_read", reason(send(read, b)))
        assertEquals("required_skills_not_read", reason(send(write, b)))
    }

    @Test fun serverFailureFilteredReadUnauthenticatedAndSearchNeverCredit() {
        bodies.remove(one)
        assertTrue(send(skill(one))!!.getBoolean("isError"))
        assertEquals("required_skills_not_read", reason(send(skill(two).copy(usesOutputFilter = true))))
        assertEquals("required_skills_not_read", reason(send(
            ToolCall("wkappbot_cli", listOf("skill", "read", two, "--keep", "half")))))
        assertEquals("verified_session_required", reason(send(skill(two), null)))
        assertFalse(send(ToolCall("wkappbot_cli", listOf("skill", "search", "sample")))!!.getBoolean("isError"))
        assertEquals(listOf(one), fetches)
        val missing = send(write)!!.getJSONObject("structuredContent").getJSONArray("missing")
        assertEquals(listOf(one, two), (0 until missing.length()).map(missing::getString))
    }

    @Test fun interruptedAndInProgressDeliveryCannotCredit() {
        try {
            adapter.dispatch(a, skill(one)) {
                assertEquals("required_skills_not_read", reason(send(write)))
                throw IOException("disconnected fixture")
            }
            fail("expected output interruption")
        } catch (_: IOException) {}
        send(skill(one), complete = false) // e.g. transport replaced or truncated the response
        assertEquals("required_skills_not_read", reason(send(read)))
        assertEquals("required_skills_not_read", reason(send(write)))
        assertEquals(bodies[one], content(send(skill(one))))
        assertEquals(bodies[two], content(send(skill(two))))
        assertNull(send(write))
    }
}
