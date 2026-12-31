package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AgentDispatchTest {
    private val brief = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo the thing."
    private val codexBrief = "wkappbot skill read gpt-reflection\n$brief"
    private val agyBrief = "wkappbot skill read agy-root-reflection\n$brief"

    @Test fun execAgentCmdAndTheAgentVerbAreRecognised() {
        assertTrue(AgentDispatch.matches(listOf("exec", "Agent.cmd", "--model", "codex")))
        assertTrue(AgentDispatch.matches(listOf("exec", "bin/agent.cmd")))
        assertTrue(AgentDispatch.matches(listOf("agent", "--model", "x")))
        assertFalse(AgentDispatch.matches(listOf("exec", "com.android.settings"))); assertFalse(AgentDispatch.matches(listOf("a11y", "tree")))
    }

    @Test fun parseReadsModelAndFileOrInlineBriefAndRejectsTheRest() {
        val ok = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--file", "briefs/b.txt")) { if (it == "briefs/b.txt") brief else null }
        assertEquals("codex", (ok as AgentDispatch.Parsed.Ok).request.model); assertEquals(brief, ok.request.brief)
        assertTrue(AgentDispatch.parse(listOf("agent", "--brief", brief)) { null } is AgentDispatch.Parsed.Error) // no model
        assertEquals("brief_not_found", (AgentDispatch.parse(listOf("agent", "--model", "m", "--file", "x")) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--model", "m", "--rm")) { null } as AgentDispatch.Parsed.Error).code)
    }

    @Test fun newLoginIsAnExplicitFlagAndIsOffByDefault() {
        val plain = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--brief", brief)) { null } as AgentDispatch.Parsed.Ok
        assertFalse(plain.request.newLogin)
        val fresh = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--new-login", "--brief", brief)) { null } as AgentDispatch.Parsed.Ok
        assertTrue(fresh.request.newLogin); assertEquals(brief, fresh.request.brief)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--model", "codex", "--new-login", "x", "--brief", brief)) { null } as AgentDispatch.Parsed.Error).code)
    }

    @Test fun aBriefWithoutThreeSkillReadsIsRefusedAndOneWithThemPasses() {
        assertNull(AgentDispatch.guard("codex", codexBrief))
        assertNotNull(AgentDispatch.guard("codex", "wkappbot skill read a\nwkappbot skill read b\nDo it."))
        assertNotNull(AgentDispatch.guard("codex", "just do it"))
        assertNull(AgentDispatch.guard("proof-second", brief)) // a model with no reflection skill keeps the three-read floor
    }

    @Test fun theReflectionSkillComesFromTheHarnessMapAndTheAgyFamily() {
        assertEquals("haiku-reflection", AgentDispatch.reflectionSkillFor("haiku"))
        assertEquals("sonnet-reflection", AgentDispatch.reflectionSkillFor("sonnet"))
        assertEquals("opus-self-reflection", AgentDispatch.reflectionSkillFor("opus"))
        assertEquals("gpt-reflection", AgentDispatch.reflectionSkillFor("codex"))
        assertEquals("gpt-mini-reflection", AgentDispatch.reflectionSkillFor("codex-mini"))
        assertEquals("gemini-flash-reflection", AgentDispatch.reflectionSkillFor("flash"))
        assertEquals("agy-root-reflection", AgentDispatch.reflectionSkillFor("agy"))
        assertEquals("agy-gemini-pro-reflection", AgentDispatch.reflectionSkillFor("agy-gemini-pro"))
        assertEquals("agy-gemini-flash-reflection", AgentDispatch.reflectionSkillFor("agy-flash"))
        assertEquals("agy-gemini-flash-lite-reflection", AgentDispatch.reflectionSkillFor("agy-gemini-flash-lite"))
        assertNull(AgentDispatch.reflectionSkillFor("proof-second"))
    }

    @Test fun aBriefWithoutTheModelsOwnReflectionIsRefusedWithTheExactSkillId() {
        for (model in listOf("agy", "codex")) {
            val refl = AgentDispatch.reflectionSkillFor(model)!!
            val refusal = AgentDispatch.guard(model, brief)
            assertNotNull(refusal)
            assertTrue(refusal!!.startsWith("REFUSED[reflection-lock]:"))
            assertTrue(refusal.contains("wkappbot skill read $refl"))
            // the whole read line counts, a -ref sibling does not
            assertNotNull(AgentDispatch.guard(model, "wkappbot skill read $refl-ref\n$brief"))
            assertNull(AgentDispatch.guard(model, "wkappbot skill read $refl\n$brief"))
        }
        assertNull(AgentDispatch.guard("agy", agyBrief))
    }

    @Test fun aMissedReflectionBlocksTheNextAgentCmdCallUntilABriefCarriesIt() {
        val lock = AgentDispatch.ReflectionLock()
        assertNull(lock.check("owner", "agy", agyBrief)) // first call names the reflection: passes at once
        assertNull(lock.owed("owner"))
        val missed = lock.check("owner", "agy", brief)
        assertTrue(missed!!.startsWith("REFUSED[reflection-lock]:"))
        assertEquals("agy-root-reflection", lock.owed("owner"))
        val next = lock.check("owner", "agy", brief) // the next call stays blocked, naming the exact skill id
        assertTrue(next!!.startsWith("REFUSED[reflection-lock]:"))
        assertTrue(next.contains("wkappbot skill read agy-root-reflection"))
        assertNull(lock.check("owner", "agy", agyBrief)) // the line added: passes and clears the debt
        assertNull(lock.owed("owner"))
        assertNull(lock.check("other", "agy", agyBrief))
    }

    @Test fun bypassEnvironmentVariablesDoNotTurnTheReflectionLockOff() {
        val names = listOf("AGENT_REFLECTION_SKIP", "REFLECTION_LOCK_OFF", "SKIP_REFLECTION_LOCK", "WKHARNESS_SKIP_REFLECTION", "WK_REFLECTION_BYPASS")
        val saved = names.associateWith { System.getProperty(it) }
        try {
            names.forEach { System.setProperty(it, "1") }
            val lock = AgentDispatch.ReflectionLock()
            assertTrue(lock.check("owner", "agy", brief)!!.startsWith("REFUSED[reflection-lock]:"))
            assertNotNull(AgentDispatch.guard("agy", brief))
            assertNotNull(lock.check("owner", "codex", brief))
        } finally {
            names.forEach { n ->
                val v = saved[n]
                if (v != null) System.setProperty(n, v) else System.clearProperty(n)
            }
        }
    }

    @Test fun theModelPicksAPairedPeerByNameNeverTheCallerItself() {
        val peers = listOf(AiMailbox.Peer("1", "Claude (ab12)", true), AiMailbox.Peer("2", "Codex (cd34)", true))
        assertEquals("2", AgentDispatch.pick(peers, "codex", "1")!!.id)
        assertNull(AgentDispatch.pick(peers, "claude", "1")); assertNull(AgentDispatch.pick(peers, "gemini", null))
    }

    @Test fun dispatchedBriefReachesThePairedAiThroughTheMailboxAsASectorTask() {
        val box = AiMailbox { 0L }
        box.seen("caller", "Dot"); box.seen("worker", "Codex")
        val to = box.peers().first { it.name == "Codex" }.id
        val sent = box.send("caller", to, "[sector_task s1] $brief", "sector-s1", null, kind = "sector_task")
        assertTrue(sent.ok)
        val got = box.receive("worker").single()
        assertEquals("sector_task", got.kind); assertTrue(got.text.startsWith("[sector_task s1]"))
    }

    @Test fun fileReaderStaysInsideTheFilesFolder() {
        val dir = java.nio.file.Files.createTempDirectory("agent").toFile()
        java.io.File(dir, "b.txt").writeText("hi")
        val read = AgentDispatch.fileReader(dir)
        assertEquals("hi", read("b.txt")); assertNull(read("../etc/passwd")); assertNull(read("missing.txt"))
    }

    @Test fun aNoticeForTheStartingSessionArrivesWithItsKind() {
        val box = AiMailbox { 0L }
        box.seen("cred", "Dot"); box.register("cred", "s1", "Dot")
        box.notice("cred", "s1", "task_done", "task t1 (a11y_history) done")
        val n = box.collect("cred", "s1").single()
        assertEquals("task_done", n.kind); assertEquals("AppBot", n.from)
        assertTrue(box.collect("cred", "other").isEmpty())
    }
}
