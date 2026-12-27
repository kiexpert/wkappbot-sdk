package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ExecModulesTest {
    private fun folder(): File = java.nio.file.Files.createTempDirectory("modules").toFile()

    /** Collects the local files of a script named main.js inside [dir], the way ExecTool.load does for a node script. */
    private fun collect(dir: File, text: String, appData: File? = null, work: File = dir): ExecModules.Collected {
        val main = File(dir, "main.js").apply { writeText(text) }
        return ExecModules.collect(main.canonicalPath, text, work, appData, null)
    }

    @Test fun aRequiredFileIsCollectedWithTheBytesThatWillRun() {
        val dir = folder()
        File(dir, "lib.js").writeText("module.exports = 1")
        val ok = collect(dir, "console.log(require('./lib'))") as ExecModules.Collected.Ok
        assertEquals(1, ok.modules.size)
        assertEquals(File(dir, "lib.js").canonicalPath, File(ok.modules[0].path).canonicalPath)
        assertEquals("module.exports = 1", ok.modules[0].text)
    }

    @Test fun aRequireInsideAModuleIsCollectedToo() {
        val dir = folder()
        File(dir, "a.js").writeText("module.exports = require('./b.cjs')")
        File(dir, "b.cjs").writeText("module.exports = 2")
        val ok = collect(dir, "require('./a.js')") as ExecModules.Collected.Ok
        assertEquals(listOf("a.js", "b.cjs"), ok.modules.map { File(it.path).name })
    }

    @Test fun aRequireOfAFileThatDoesNotExistIsRefusedBeforeAnythingRuns() {
        val dir = folder()
        val refused = collect(dir, "require('./missing')") as ExecModules.Collected.Refused
        assertTrue(refused.why.contains("names no local file"))
    }

    @Test fun aNonLiteralRequireIsNotCollectedAndNodeStillRefusesIt() {
        val dir = folder()
        val ok = collect(dir, "const name = './x'; require(name)") as ExecModules.Collected.Ok
        assertTrue(ok.modules.isEmpty())
    }

    @Test fun aScriptWithNoLocalRequireHasNoModules() {
        val dir = folder()
        val ok = collect(dir, "console.log(require('node:path').sep)") as ExecModules.Collected.Ok
        assertTrue(ok.modules.isEmpty())
    }

    @Test fun moreThanEightModulesAreRefused() {
        val dir = folder()
        for (i in 1..9) File(dir, "m$i.js").writeText("module.exports = $i")
        val text = (1..9).joinToString("\n") { "require('./m$it')" }
        val refused = collect(dir, text) as ExecModules.Collected.Refused
        assertTrue(refused.why, refused.why.contains("more than ${ExecModules.MAX_MODULES} local files"))
    }

    @Test fun eightModulesAreAllowed() {
        val dir = folder()
        for (i in 1..8) File(dir, "m$i.js").writeText("module.exports = $i")
        val text = (1..8).joinToString("\n") { "require('./m$it')" }
        assertEquals(8, (collect(dir, text) as ExecModules.Collected.Ok).modules.size)
    }

    @Test fun aTotalOverTheSharedCapIsRefusedEvenWhenEachFileIsUnderTheGateCap() {
        val dir = folder()
        val each = ExecTool.MAX_SCRIPT_BYTES - 1000 // under the per-file cap; five of them pass 32 KB
        for (i in 1..5) File(dir, "big$i.js").writeText("/".repeat(each))
        val text = (1..5).joinToString("\n") { "require('./big$it')" }
        val refused = collect(dir, text) as ExecModules.Collected.Refused
        assertTrue(refused.why, refused.why.contains("${ExecModules.MAX_TOTAL_BYTES} bytes in all"))
    }

    @Test fun aModuleOverTheGateCapIsRefused() {
        val dir = folder()
        File(dir, "long.js").writeText("/".repeat(ExecTool.MAX_SCRIPT_BYTES + 1))
        val refused = collect(dir, "require('./long')") as ExecModules.Collected.Refused
        assertTrue(refused.why, refused.why.contains("longer than"))
    }

    @Test fun aModuleInTheAppsPrivateFilesIsRefused() {
        val app = folder()
        val work = File(app, "work").apply { mkdirs() }
        File(app, "secret.js").writeText("module.exports = 'token'")
        val refused = collect(work, "require('../secret')", appData = app, work = work) as ExecModules.Collected.Refused
        assertTrue(refused.why, refused.why.contains("private files"))
    }

    @Test fun pathAsWrittenIsTriedBeforeJsAndCjs() {
        val dir = folder()
        File(dir, "x").writeText("exact")
        File(dir, "x.js").writeText("js")
        assertEquals(File(dir, "x").canonicalPath, File(ExecModules.resolve(File(dir, "main.js").canonicalPath, "./x")!!).canonicalPath)
        assertEquals(File(dir, "x.js").canonicalPath, File(ExecModules.resolve(File(dir, "main.js").canonicalPath, "./x.js")!!).canonicalPath)
    }
}
