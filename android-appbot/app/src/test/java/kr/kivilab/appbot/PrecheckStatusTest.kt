package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PrecheckStatusTest {

    private fun strings(o: JSONObject, key: String) =
        (0 until o.getJSONArray(key).length()).map { o.getJSONArray(key).getString(it) }

    private fun ints(o: JSONObject, key: String) =
        (0 until o.getJSONArray(key).length()).map { o.getJSONArray(key).getInt(it) }

    @Test fun theProcessBlockCarriesPidProcessVersionAbisMemoryAndStart() {
        val p = PrecheckStatus.processJson(4321, "kr.kivilab.appbot", "7.14.386", 1947L, false,
            listOf("arm64-v8a", "armeabi-v7a"), 268435456L, 134217728L, 67108864L,
            1073741824L, 7818182656L, false, 123456L, 98765L, 1700000000000L)
        assertEquals(4321, p.getInt("pid"))
        assertEquals("kr.kivilab.appbot", p.getString("processName"))
        assertEquals("7.14.386", p.getString("versionName"))
        assertEquals(1947L, p.getLong("versionCode"))
        assertFalse(p.getBoolean("play"))
        assertEquals(listOf("arm64-v8a", "armeabi-v7a"), strings(p, "abis"))
        val m = p.getJSONObject("memory")
        assertEquals(268435456L, m.getLong("heapMaxBytes"))
        assertEquals(134217728L, m.getLong("heapTotalBytes"))
        assertEquals(67108864L, m.getLong("heapFreeBytes"))
        assertEquals(1073741824L, m.getLong("availMemBytes"))
        assertEquals(7818182656L, m.getLong("totalMemBytes"))
        assertFalse(m.getBoolean("lowMemory"))
        assertEquals(123456L, p.getLong("startedElapsedRealtimeMs"))
        assertEquals(98765L, p.getLong("uptimeMs"))
        assertEquals(1700000000000L, p.getLong("startedAtEpochMs"))
        assertEquals(setOf("pid", "processName", "versionName", "versionCode", "play", "abis", "memory",
            "startedElapsedRealtimeMs", "uptimeMs", "startedAtEpochMs"), p.keys().asSequence().toSet())
    }

    @Test fun thePlayFlagIsABooleanAndLongNamesAreBounded() {
        val p = PrecheckStatus.processJson(1, "x", "y", 1L, true, emptyList(), 1L, 1L, 1L, 1L, 1L, true, 0L, 0L, 0L)
        assertTrue(p.getBoolean("play"))
        assertEquals(0, p.getJSONArray("abis").length())
        assertTrue(p.getJSONObject("memory").getBoolean("lowMemory"))
        assertTrue(PrecheckStatus.processJson(1, "p".repeat(500), "v".repeat(500), 1L, false, emptyList(),
            0L, 0L, 0L, 0L, 0L, false, 0L, 0L, 0L).getString("processName").length <= 120)
    }

    @Test fun runtimeFilesReportOnlyWhatIsPresent() {
        val root = Files.createTempDirectory("precheck-files").toFile()
        try {
            val nativeDir = File(root, "lib").apply { mkdirs() }
            for (f in listOf("libwkpython.so", "libwknode_run.so", "libwkcli.so")) File(nativeDir, f).writeText("x")
            val home = File(root, "home")
            File(home, "bin").mkdirs()
            File(home, "bin/wkhush.wasm").writeText("wasm")
            val files = PrecheckStatus.runtimeFilesJson(nativeDir, home, runtimesInstalled = true, bundledTools = setOf("gh", "jq"))
            assertTrue(files.getBoolean("libwkcli"))
            assertFalse(files.getBoolean("libwkhippo"))
            assertFalse(files.getBoolean("libwksh"))
            assertTrue(files.getBoolean("libwkpython"))
            assertTrue(files.getBoolean("libwknode_run"))
            assertFalse(files.getBoolean("libwkt_gh"))
            assertTrue(files.getBoolean("wkhush"))
            assertTrue(files.getBoolean("python3"))
            assertTrue(files.getBoolean("node"))
            assertTrue(files.getBoolean("gh"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aHomeProgramIsAlsoFoundInLocalBinAndMissingRuntimesReportFalse() {
        val root = Files.createTempDirectory("precheck-home").toFile()
        try {
            val home = File(root, "home")
            File(home, ".local/bin").mkdirs()
            File(home, ".local/bin/wkhush.js").writeText("js")
            assertTrue(PrecheckStatus.homeProgramAvailable(home, "wkhush"))
            assertFalse(PrecheckStatus.homeProgramAvailable(home, "other"))
            val files = PrecheckStatus.runtimeFilesJson(File(root, "lib").apply { mkdirs() }, home, false, emptySet())
            assertTrue(files.getBoolean("wkhush"))
            assertFalse(files.getBoolean("python3"))
            assertFalse(files.getBoolean("node"))
            assertFalse(files.getBoolean("gh"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun childCountsAddUpAndNeverGoNegative() {
        val c = PrecheckStatus.childrenJson(2, 1, 3)
        assertEquals(2, c.getInt("waitingRuntimes"))
        assertEquals(1, c.getInt("backgroundTasks"))
        assertEquals(3, c.getInt("procPrograms"))
        assertEquals(6, c.getInt("total"))
        assertEquals(0, PrecheckStatus.childrenJson(-1, 0, 0).getInt("total"))
    }

    @Test fun permissionsBlockMapsEachGate() {
        val p = PrecheckStatus.permissionsJson(accessibilityEnabled = true, accessibilityBound = false,
            canDrawOverlays = true, notificationPermissionGranted = false, shizukuInstalled = true,
            batteryOptimizationExempt = false)
        assertTrue(p.getBoolean("accessibilityServiceEnabled"))
        assertFalse(p.getBoolean("accessibilityServiceBound"))
        assertTrue(p.getBoolean("canDrawOverlays"))
        assertFalse(p.getBoolean("notificationPermissionGranted"))
        assertTrue(p.getBoolean("shizukuInstalled"))
        assertFalse(p.getBoolean("batteryOptimizationExempt"))
        assertEquals(6, p.length())
    }

    @Test fun theMailBlockIsCountsAndOneBooleanWithNoIdentityOrText() {
        val m = PrecheckStatus.mailJson(3, 1, true, 5)
        assertEquals(setOf("recipients", "activeLeases", "wakeTargetSet", "queued"), m.keys().asSequence().toSet())
        assertEquals(3, m.getInt("recipients"))
        assertEquals(1, m.getInt("activeLeases"))
        assertTrue(m.getBoolean("wakeTargetSet"))
        assertEquals(5, m.getInt("queued"))
        val text = m.toString()
        for (forbidden in listOf("wakeApp", "wakeInput", "wakeSend", "wakeText", "session", "token", "name", "id", "text"))
            assertFalse("mail block carries $forbidden", text.contains(forbidden))
        assertEquals(0, PrecheckStatus.mailJson(-1, -1, false, -5).getInt("queued"))
    }

    @Test fun skillsLockOwnerGitAndDisplayBlocks() {
        val s = PrecheckStatus.skillsLockJson(null, false)
        assertTrue(s.isNull("listVersion"))
        assertFalse(s.getBoolean("listRequired"))
        val loaded = PrecheckStatus.skillsLockJson("v1", true)
        assertEquals("v1", loaded.getString("listVersion"))
        assertTrue(loaded.getBoolean("listRequired"))
        assertEquals("enrolled", PrecheckStatus.ownerGitJson("enrolled").getString("loginState"))
        val meta = ScreenMeta("com.example.app", 42, 0, true, "com.example.ime", listOf(0, 1200, 1080, 2200))
        val changes = changes(2, listOf("ime_visible"), 12345L)
        val d = PrecheckStatus.displayJson(listOf(2, 0, 2), meta, changes)
        assertEquals(listOf(0, 2), ints(d, "displayIds"))
        assertEquals("com.example.app", d.getString("focusedPackage"))
        assertEquals(42, d.getInt("focusedWindowId"))
        assertEquals(0, d.getInt("displayId"))
        assertTrue(d.getBoolean("imeVisible"))
        assertEquals("com.example.ime", d.getString("imePackage"))
        assertEquals(listOf(0, 1200, 1080, 2200), ints(d, "imeBounds"))
        assertEquals(2, d.getJSONObject("changes").getInt("count"))
        assertEquals("ime_visible", d.getJSONObject("changes").getJSONArray("lastKinds").getString(0))
        assertEquals(12345L, d.getJSONObject("changes").getLong("lastAtElapsedMs"))
        assertEquals(setOf("displayIds", "focusedPackage", "focusedWindowId", "displayId", "imeVisible", "imePackage", "imeBounds", "changes"),
            d.keys().asSequence().toSet())
        val empty = PrecheckStatus.displayJson(emptyList(), NO_SCREEN_META)
        assertTrue(empty.isNull("focusedPackage"))
        assertTrue(empty.isNull("focusedWindowId"))
        assertTrue(empty.isNull("displayId"))
        assertFalse(empty.getBoolean("imeVisible"))
        assertTrue(empty.isNull("imePackage"))
        assertTrue(empty.isNull("imeBounds"))
        assertEquals(0, empty.getJSONArray("displayIds").length())
        assertEquals(0, empty.getJSONObject("changes").length())
    }

    private fun changes(count: Int, kinds: List<String>, at: Long): JSONObject = JSONObject()
        .put("count", count).put("lastKinds", org.json.JSONArray(kinds)).put("lastAtElapsedMs", at)

    @Test fun beforeTheSubscribeStepTheDisplayBlockHasOnlyDisplayIds() {
        val ids = PrecheckStatus.preSubscribeDisplayJson(listOf(2, 0, 2))
        assertEquals(setOf("displayIds", "screenMeta"), ids.keys().asSequence().toSet())
        assertEquals(listOf(0, 2), ints(ids, "displayIds"))
        assertEquals("after_subscribe", ids.getString("screenMeta"))
        val text = ids.toString()
        for (hidden in listOf("focusedPackage", "focusedWindowId", "displayId\"", "imeVisible", "imePackage", "imeBounds", "changes"))
            assertFalse("pre-subscribe display block carries $hidden", text.contains(hidden))
    }

    @Test fun theReportHasAllEightSections() {
        val report = PrecheckStatus.json(PrecheckStatus.processJson(1, "p", "v", 1L, false, emptyList(),
            0L, 0L, 0L, 0L, 0L, false, 0L, 0L, 0L), JSONObject(), JSONObject(), JSONObject(), JSONObject(),
            JSONObject(), JSONObject(), JSONObject())
        assertEquals(setOf("process", "runtimeFiles", "children", "permissions", "mail", "skillsLock", "ownerGit", "display"),
            report.keys().asSequence().toSet())
    }

    @Test fun theOwnerGitPrecheckStateIsOnlyThreeWords() {
        assertEquals("enrolled", OwnerGitLoginStatus.precheckState(OwnerGitLoginStatus.Local.ENROLLED))
        assertEquals("expired", OwnerGitLoginStatus.precheckState(OwnerGitLoginStatus.Local.EXPIRED))
        assertEquals("expired", OwnerGitLoginStatus.precheckState(OwnerGitLoginStatus.Local.RENEW_PENDING))
        for (local in listOf(OwnerGitLoginStatus.Local.NONE, OwnerGitLoginStatus.Local.INVALID,
                OwnerGitLoginStatus.Local.APP_MISMATCH, OwnerGitLoginStatus.Local.STORE_UNAVAILABLE))
            assertEquals("none", OwnerGitLoginStatus.precheckState(local))
    }
}
