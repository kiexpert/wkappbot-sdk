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

    @Test fun installIsAnExplicitOptInActionWithNoBrief() {
        val i = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "claude", "--install")) { null }
        assertEquals("claude", (i as AgentDispatch.Parsed.Install).model); assertNull(i.version)
        assertEquals("claude-opus", (AgentDispatch.parse(listOf("agent", "--install", "--model", "claude-opus")) { null } as AgentDispatch.Parsed.Install).model)
        val pinned = AgentDispatch.parse(listOf("agent", "--install", "--model", "claude", "--version", "2.1.358")) { null } as AgentDispatch.Parsed.Install
        assertEquals("2.1.358", pinned.version)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--install", "--model", "claude", "--version", "../x")) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--install")) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--install", "--model", "claude", "--brief", brief)) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--install", "--model", "claude", "--file", "b")) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--install", "--model", "claude", "--rm")) { null } as AgentDispatch.Parsed.Error).code)
    }

    @Test fun theRoutingMatrixKeepsThePairedAiWhileTheLocalCliCannotRun() {
        // (runsLocally) x (localReady) x (paired Claude connected)
        assertTrue(AgentDispatch.useLocalSector(runsLocally = true, localReady = true, hasMatchingPairedPeer = true))   // installed claude runs locally
        assertTrue(AgentDispatch.useLocalSector(runsLocally = true, localReady = true, hasMatchingPairedPeer = false))
        assertFalse("not installed + paired Claude keeps the paired routing", AgentDispatch.useLocalSector(runsLocally = true, localReady = false, hasMatchingPairedPeer = true))
        assertTrue("not installed + no paired peer answers claude_not_installed from the local road", AgentDispatch.useLocalSector(runsLocally = true, localReady = false, hasMatchingPairedPeer = false))
        assertFalse("a model the host does not run locally goes to the paired mailbox", AgentDispatch.useLocalSector(runsLocally = false, localReady = true, hasMatchingPairedPeer = true))
        assertFalse(AgentDispatch.useLocalSector(runsLocally = false, localReady = false, hasMatchingPairedPeer = false))
    }

    @Test fun theClaudeFamilyReflectionSkillsFollowTheHarnessMapAndBareClaudeStaysOnTheFloor() {
        // The desktop REFL_MAP keys (sonnet, opus, haiku) inside a claude-* model name; bare claude has no entry there either.
        assertEquals("sonnet-reflection", AgentDispatch.reflectionSkillFor("claude-sonnet"))
        assertEquals("opus-self-reflection", AgentDispatch.reflectionSkillFor("claude-opus"))
        assertEquals("haiku-reflection", AgentDispatch.reflectionSkillFor("claude-haiku"))
        assertEquals("sonnet-reflection", AgentDispatch.reflectionSkillFor("claude-sonnet-5"))
        assertNull(AgentDispatch.reflectionSkillFor("claude"))
        assertNull(AgentDispatch.guard("claude", brief))
        assertNotNull(AgentDispatch.guard("claude-sonnet", brief))
        assertTrue(AgentDispatch.guard("claude-sonnet", brief)!!.contains("wkappbot skill read sonnet-reflection"))
        assertNull(AgentDispatch.guard("claude-opus", "wkappbot skill read opus-self-reflection\n$brief"))
        assertNull(AgentDispatch.guard("claude-haiku", "wkappbot skill read haiku-reflection\n$brief"))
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
        assertEquals("agy-gemini-flash-reflection", AgentDispatch.reflectionSkillFor("agy-gemini-flash-lite")) // the phone catalogue serves no lite reflection
        assertEquals("agy-gemini-pro-reflection", AgentDispatch.reflectionSkillFor("agy-pro"))
        assertEquals("agy-gemini-pro-reflection", AgentDispatch.reflectionSkillFor("agy-pro-low"))
        assertEquals("gemini-pro-reflection", AgentDispatch.reflectionSkillFor("gemini-pro"))
        assertEquals("agy-root-reflection", AgentDispatch.reflectionSkillFor("agy-gpt")) // equal-length tie goes to the agy family
        assertEquals("agy-gemini-flash-reflection", AgentDispatch.reflectionSkillFor(" AGY-Flash "))
        assertEquals("gpt-mini-reflection", AgentDispatch.reflectionSkillFor("Codex-Mini"))
        assertNull(AgentDispatch.reflectionSkillFor("proof-second"))
    }

    @Test fun everyReflectionSkillIdIsInThePhoneCatalogue() {
        val index = org.json.JSONArray(java.io.File("../cloudflare-gateway/src/skills-index.json").readText())
        val ids = (0 until index.length()).map { index.getJSONArray(it).getString(1) }.toSet()
        for (m in listOf("haiku", "sonnet", "opus", "codex", "codex-mini", "flash", "gemini-pro", "agy", "agy-pro", "agy-pro-low", "agy-gemini-pro", "agy-flash", "agy-gemini-flash-lite", "agy-gpt", "claude-sonnet", "claude-opus", "claude-haiku")) {
            val id = AgentDispatch.reflectionSkillFor(m)!!
            assertTrue("catalogue lacks $id for model $m", id in ids)
        }
    }

    @Test fun noEnvironmentVariableIsConsultedByTheGuard() {
        val source = java.io.File("src/main/java/kr/kivilab/appbot/AgentDispatch.kt").readText()
        assertFalse(source.contains("getenv"))
        assertFalse(source.contains("getProperty"))
    }

    @Test fun aBriefWithoutTheModelsOwnReflectionIsRefusedWithTheExactSkillId() {
        for (model in listOf("agy", "codex")) {
            val refl = AgentDispatch.reflectionSkillFor(model)!!
            val refusal = AgentDispatch.guard(model, brief)
            assertNotNull(refusal)
            assertTrue(refusal!!.startsWith("REFUSED[reflection-lock]:"))
            assertTrue(refusal.contains("wkappbot skill read $refl"))
            // the whole read line counts, a -ref or -howto sibling does not
            assertNotNull(AgentDispatch.guard(model, "wkappbot skill read $refl-ref\n$brief"))
            assertNotNull(AgentDispatch.guard(model, "wkappbot skill read $refl-howto\n$brief"))
            assertNull(AgentDispatch.guard(model, "wkappbot skill read $refl\n$brief"))
            // quoted, backticked, sentence-final period and upper case still count
            assertNull(AgentDispatch.guard(model, "WKAPPBOT SKILL READ $refl.\n$brief"))
            assertNull(AgentDispatch.guard(model, "`wkappbot skill read $refl`\n$brief"))
            assertNull(AgentDispatch.guard(model, "\"wkappbot skill read $refl\"\n$brief"))
        }
        assertNull(AgentDispatch.guard("agy", agyBrief))
        assertNotNull(AgentDispatch.guard("agy", "wkappbot skill read agy-gemini-pro-reflection\nwkappbot skill read a\nwkappbot skill read b")) // the pro reflection line does not stand in for the root one
    }

    @Test fun aMissedReflectionBlocksTheNextAgentCmdCallUntilABriefCarriesIt() {
        val lock = AgentDispatch.ReflectionLock()
        assertNull(lock.check("owner:s1", "agy", agyBrief)) // first call names the reflection: passes at once
        assertNull(lock.owed("owner:s1"))
        val missed = lock.check("owner:s1", "agy", brief)
        assertTrue(missed!!.startsWith("REFUSED[reflection-lock]:"))
        assertEquals("agy-root-reflection", lock.owed("owner:s1"))
        assertNull(lock.check("owner:s2", "agy", agyBrief)) // another session has no debt while owner:s1 owes
        val next = lock.check("owner:s1", "agy", brief) // the next agy call stays blocked, naming the exact skill id
        assertTrue(next!!.startsWith("REFUSED[reflection-lock]:"))
        assertTrue(next.contains("wkappbot skill read agy-root-reflection"))
        assertNull(lock.check("owner:s1", "codex", codexBrief)) // a correct call for another model passes on its own guard
        assertEquals("agy-root-reflection", lock.owed("owner:s1")) // and leaves the agy debt owed
        assertNull(lock.check("owner:s1", "agy", agyBrief)) // the line added: passes and clears the debt
        assertNull(lock.owed("owner:s1"))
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
