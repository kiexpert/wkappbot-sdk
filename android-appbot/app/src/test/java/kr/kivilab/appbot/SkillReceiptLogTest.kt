package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The locks look at the session files each AI app left on the phone, so a client that opens a new MCP session per call reads once. */
class SkillReceiptLogTest {
    private var now = System.currentTimeMillis() // the files carry the real time
    private val hash = "a".repeat(64)
    private val root = File(Files.createTempDirectory("receipts").toFile(), "sessions")
    private val owner = SessionLog.ownerKey("token-one-0123456789")
    private val other = SessionLog.ownerKey("token-two-0123456789")
    private var kept: String? = null
    private val tap = JSONObject()

    /** The app; a second one over the same files is the app after a restart. */
    private inner class Phone(version: String? = "v1") {
        val ids = McpSessionIds({ now }, store = object : McpSessionIds.Store {
            override fun load() = kept
            override fun save(text: String) { kept = text }
        })
        val log = SessionLog(root, "t", clock = { now })
        val sectors = HashSet<String>()
        private val registry = ClientRegistry(object : TokenStore {
            override fun read(): String? = null
            override fun legacyToken(): String? = null
            override fun write(json: String) = true
        })
        val gate = McpActionGate { now }.also {
            it.listRequired = true
            it.receipts = SkillReceiptLog(ids, registry, { log }, { s -> s in sectors })
            if (version != null) it.setRequired(RequiredSkills(version, mapOf("on-load" to hash)))
        }
        fun open(client: String?, by: String = owner) = ids.open(by).also { s -> client?.let { ids.bindClient(s, it) } }
        fun frame(session: String, vararg kv: Pair<String, Any>) = JSONObject().put("type", "gate_receipt").put("session", session).also { o -> kv.forEach { o.put(it.first, it.second) } }
        fun read(session: String) = GateReceipts.apply(gate, frame(session, "kind" to "read", "skill" to "on-load", "hash" to hash, "list_version" to "v1"))
        fun search(session: String) = GateReceipts.apply(gate, frame(session, "kind" to "search", "words" to 4))
        fun lock(session: String) = (gate.check(session, "a11y_tap", tap) as? McpActionGate.Decision.Refuse)?.lock
    }

    private fun rows() = root.walkTopDown().filter { it.name.endsWith(".jsonl") }.flatMap { it.readLines() }.map { JSONObject(it) }.toList()

    @Test fun aReadAnsweredByTheGatewayIsARowOfTheSessionFile() {
        val p = Phone(); val s = p.open("chatgpt")
        assertTrue(p.read(s))
        val row = rows().single()
        assertEquals("skill_receipt", row.getString("subtype"))
        assertEquals("on-load", row.getString("skill"))
        assertEquals(hash, row.getString("hash"))
        assertTrue(File(root, "chatgpt/$s.jsonl").isFile)
    }

    @Test fun aNewSessionOfTheSameAppPassesBothLocks() {
        val p = Phone()
        assertTrue(p.read(p.open("chatgpt")))
        assertEquals("intent", p.lock(p.open("chatgpt")))
        assertTrue(p.search(p.open("chatgpt")))
        assertNull(p.lock(p.open("chatgpt")))
    }

    @Test fun theFilesStillCountAfterTheAppRestarts() {
        val p = Phone(); p.read(p.open("chatgpt")); p.search(p.open("chatgpt"))
        val again = Phone()
        assertNull(again.lock(again.open("chatgpt")))
    }

    @Test fun anotherAppAnotherTokenAnUnnamedSessionAndASectorReadForThemselves() {
        val p = Phone(); p.read(p.open("chatgpt")); p.search(p.open("chatgpt"))
        assertEquals("skills", p.lock(p.open("claude")))
        assertEquals("skills", p.lock(p.open("chatgpt", other)))
        assertEquals("skills", p.lock(p.open(null)))
        assertEquals("skills", p.lock(p.open(CallerScope.UNKNOWN)))
        val sector = p.open("chatgpt").also { p.sectors.add(it) }
        assertEquals("skills", p.lock(sector))
    }

    @Test fun aSectorsReadOpensNothingForItsApp() {
        val p = Phone(); val sector = p.open("chatgpt").also { p.sectors.add(it) }
        assertTrue(p.read(sector))
        assertEquals("skills", p.lock(p.open("chatgpt")))
    }

    @Test fun aReadEndsAfterADayASearchAfterHalfAnHourAndANewListAsksAgain() {
        val p = Phone(); p.read(p.open("chatgpt")); p.search(p.open("chatgpt"))
        now += McpActionGate.INTENT_IDLE_MS
        assertEquals("intent", p.lock(p.open("chatgpt")))
        p.gate.setRequired(RequiredSkills("v2", mapOf("on-load" to hash)))
        assertEquals("skills", p.lock(p.open("chatgpt")))
        p.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
        now += McpActionGate.PAIRING_TTL_MS
        assertEquals("skills", p.lock(p.open("chatgpt")))
        val again = Phone()
        assertEquals("skills", again.lock(again.open("chatgpt")))
    }

    @Test fun aReadThatArrivesBeforeTheListCountsForTheExactListOnly() {
        val p = Phone(version = null)
        assertTrue(p.read(p.open("chatgpt")))
        p.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to "b".repeat(64))))
        assertEquals("skills", p.lock(p.open("chatgpt")))
        p.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
        assertEquals("intent", p.lock(p.open("chatgpt")))
    }

    @Test fun deletingTheRecordsForgetsTheReads() {
        val p = Phone(); p.read(p.open("chatgpt"))
        p.log.clearRecords()
        assertEquals("skills", p.lock(p.open("chatgpt")))
    }
}
