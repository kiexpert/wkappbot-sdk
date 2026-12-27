package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FamilyHookSetupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // The gradle line from the secD31 brief: a foreign command that must survive a merge byte for byte.
    private val gradleLine = "ANDROID_HOME=/x/androidkit/sdk gradle -p TREE/android-appbot -I mirror.init.gradle.kts :app:testDebugUnitTest --console=plain"
    private val script = "#!/bin/sh\necho wk-family-hook\n"

    private fun paths(): FamilyHookPaths {
        val root = tmp.root
        val gate = File(root, "gate/wkharness-lite.sh").apply { parentFile.mkdirs(); writeText("#!/bin/sh\nexit 0\n") }
        return FamilyHookPaths(
            hookScript = File(root, "hook/wk-family-hook.sh"),
            shellGate = gate,
            workDir = File(root, "work"),
            agyHooksJson = File(root, "home/.gemini/config/hooks.json"),
            codexHooksJson = File(root, "home/.codex/hooks.json"),
        )
    }

    private fun obj(text: String): Map<*, *> = MiniJson.parse(text) as Map<*, *>

    private fun preToolUse(doc: Map<*, *>): List<*> = ((doc["hooks"] as Map<*, *>)["PreToolUse"] as List<*>)

    @Test
    fun freshFolderIsReadyAndWritesAllThree() {
        val p = paths()
        assertEquals(FamilyHookResult.Ready, FamilyHookSetup.ensureReady(p, script))
        assertEquals(script, p.hookScript.readText())
        val agy = obj(p.agyHooksJson.readText())
        assertTrue(agy["wkharness"].toString().contains("wk-family-hook.sh\" agy pre"))
        val codex = obj(p.codexHooksJson.readText())
        assertTrue(preToolUse(codex).toString().contains("wk-family-hook.sh\" codex pre"))
    }

    @Test
    fun mergeKeepsForeignEntriesAndTheirOrder() {
        val p = paths()
        p.agyHooksJson.parentFile.mkdirs()
        p.agyHooksJson.writeText("""{"other":{"PreToolUse":[{"matcher":"x","hooks":[{"type":"command","command":"foo","timeout":5}]}]}}""")
        p.codexHooksJson.parentFile.mkdirs()
        p.codexHooksJson.writeText(
            """{"model":"gpt","hooks":{"SessionStart":[{"matcher":".*","hooks":[{"type":"command","command":"eye tick"}]}],""" +
                """"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"$gradleLine"}]}]}}""",
        )
        assertEquals(FamilyHookResult.Ready, FamilyHookSetup.ensureReady(p, script))

        val agy = obj(p.agyHooksJson.readText())
        assertTrue("foreign agy key kept", agy.containsKey("other"))
        assertTrue("agy foreign command kept", agy["other"].toString().contains("foo"))

        val codex = obj(p.codexHooksJson.readText())
        assertEquals("gpt", codex["model"])
        assertTrue("SessionStart kept", ((codex["hooks"] as Map<*, *>)["SessionStart"]).toString().contains("eye tick"))
        val pre = preToolUse(codex)
        assertEquals("ours first, foreign group kept", 2, pre.size)
        assertTrue("gradle line byte for byte", pre[1].toString().contains(gradleLine))
    }

    @Test
    fun secondRunIsIdempotent() {
        val p = paths()
        assertEquals(FamilyHookResult.Ready, FamilyHookSetup.ensureReady(p, script))
        val first = listOf(p.agyHooksJson.readText(), p.codexHooksJson.readText())
        assertEquals(FamilyHookResult.Ready, FamilyHookSetup.ensureReady(p, script))
        assertEquals(first, listOf(p.agyHooksJson.readText(), p.codexHooksJson.readText()))
        assertEquals("our group is not duplicated", 1, preToolUse(obj(p.codexHooksJson.readText())).size)
    }

    @Test
    fun brokenAgyFileIsNotReadyAndUntouched() {
        val p = paths()
        p.agyHooksJson.parentFile.mkdirs()
        p.agyHooksJson.writeText("{not json")
        val r = FamilyHookSetup.ensureReady(p, script)
        assertTrue("reason names the file", r is FamilyHookResult.NotReady && r.reason.contains("not plain JSON"))
        assertEquals("{not json", p.agyHooksJson.readText())
        assertTrue("no write before the refusal", !p.codexHooksJson.exists())
    }

    @Test
    fun unexpectedCodexShapeIsNotReady() {
        val p = paths()
        p.codexHooksJson.parentFile.mkdirs()
        p.codexHooksJson.writeText("""{"hooks":[1,2]}""")
        val r = FamilyHookSetup.ensureReady(p, script)
        assertTrue(r is FamilyHookResult.NotReady && r.reason.contains("unexpected hooks shape"))
        assertTrue("agy not written when codex refused", !p.agyHooksJson.exists())
    }

    @Test
    fun missingGateIsNotReady() {
        val p = paths()
        p.shellGate.delete()
        val r = FamilyHookSetup.ensureReady(p, script)
        assertTrue(r is FamilyHookResult.NotReady && r.reason.contains("shell gate"))
    }

    @Test
    fun emptyScriptIsNotReady() {
        val r = FamilyHookSetup.ensureReady(paths(), "   ")
        assertTrue(r is FamilyHookResult.NotReady)
    }

    @Test
    fun jsonWritesBackWhatItRead() {
        val text = """{"a":"안녕\n\"q\"\\","b":[1,2.5,true,null,{}],"c":{}}"""
        assertEquals(MiniJson.parse(text), MiniJson.parse(MiniJson.write(MiniJson.parse(text))))
    }
}
