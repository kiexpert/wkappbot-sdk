package kr.kivilab.appbot

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Plain JVM tests of the AI app a11y session-capture core: opt-in OFF, allowlist, trailing
 * debounce, hash dedup + monotonic seq, secure/password/OTP/payment skips (0 bytes of secret),
 * bounded JSONL rotation, metadata_only vs summary, and webview-heavy normalization.
 */
class AiAppSessionCaptureTest {
    private val pickle = "com.pickle.client"
    private val chatgpt = "com.openai.chatgpt"
    private val claude = "com.anthropic.claude"

    private fun tempDir(): File = Files.createTempDirectory("aiapp-a11y-test").toFile()

    private fun config(
        enabled: Boolean = true,
        allowlist: Set<String> = setOf(pickle),
        debounceMs: Long = 400L,
        mode: AiAppCaptureMode = AiAppCaptureMode.METADATA_ONLY,
        maxFileBytes: Long = AiAppSessionCaptureCore.DEFAULT_MAX_FILE_BYTES,
        maxRotatedFiles: Int = AiAppSessionCaptureCore.DEFAULT_MAX_ROTATED_FILES,
        maxSummaryChars: Int = AiAppSessionCaptureCore.DEFAULT_MAX_SUMMARY_CHARS,
    ) = AiAppCaptureConfig(enabled, allowlist, debounceMs, mode, maxFileBytes, maxRotatedFiles, maxSummaryChars)

    private fun core(dir: File, cfg: AiAppCaptureConfig = config(), seq: Long = 0L): AiAppSessionCaptureCore =
        AiAppSessionCaptureCore(
            AiAppSessionJsonlWriter(dir, maxFileBytes = cfg.maxFileBytes, maxRotatedFiles = cfg.maxRotatedFiles),
            cfg, seq,
        )

    private fun snapshot(
        pkg: String? = pickle,
        vararg texts: String,
        secure: Boolean = false,
        truncated: Boolean = false,
    ): ScreenSnapshot = ScreenSnapshot(pkg, 1, secure, texts.map { A11yScreenNode(text = it) }, truncated)

    private fun sessionFile(dir: File) = File(dir, AiAppSessionJsonlWriter.DEFAULT_FILE_NAME)

    private fun lines(dir: File): List<JSONObject> {
        val f = sessionFile(dir)
        if (!f.exists()) return emptyList()
        return f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { JSONObject(it) }
    }

    private fun dirBytes(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** One event followed by its debounce settle after [debounceMs]. */
    private fun capture(
        c: AiAppSessionCaptureCore,
        ts: Long,
        snap: ScreenSnapshot,
        pkg: String = snap.packageName ?: pickle,
        eventType: String = AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED,
        debounceMs: Long = 400L,
    ): CaptureDecision {
        val armed = c.onEvent(ts, pkg, eventType)
        if (armed !is CaptureDecision.Schedule) return armed
        var decision = c.settle(ts + debounceMs) { snap }
        if (decision is CaptureDecision.Schedule) decision = c.settle(ts + debounceMs + decision.delayMs) { snap }
        return decision
    }

    // ---- opt-in OFF / allowlist --------------------------------------------------------------------------------

    @Test fun defaultConfigIsOffAndRecordsNothing() {
        val dir = tempDir()
        val c = core(dir, AiAppCaptureConfig())
        assertFalse(c.currentConfig().enabled)
        assertTrue(c.currentConfig().allowlist.isEmpty())

        val ignored = c.onEvent(1_000L, pickle, AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED)
        assertTrue(ignored is CaptureDecision.Ignored)
        assertEquals("disabled", (ignored as CaptureDecision.Ignored).reason)
        val settled = c.settle(5_000L) { snapshot(pickle, "anything") }
        assertTrue(settled is CaptureDecision.Ignored)
        assertEquals("disabled", (settled as CaptureDecision.Ignored).reason)

        assertFalse(sessionFile(dir).exists())
        assertEquals(0L, dirBytes(dir))
        val status = c.statusJson()
        assertEquals(0, status.getInt("records"))
        assertFalse(status.getBoolean("enabled"))
        assertEquals(0, status.getInt("skipped_not_allowlisted"))
        assertEquals(0, status.getInt("debounced_events"))
    }

    @Test fun enabledWithEmptyAllowlistSkipsEveryPackageAndWritesNothing() {
        val dir = tempDir()
        val c = core(dir, config(allowlist = emptySet()))
        for (pkg in listOf(pickle, "com.kbstar.kbbank", "com.android.chrome")) {
            val d = c.onEvent(1_000L, pkg, AiAppSessionCaptureCore.EVENT_WINDOW_STATE_CHANGED)
            assertTrue(d is CaptureDecision.Ignored)
            assertEquals("not_allowlisted", (d as CaptureDecision.Ignored).reason)
        }
        assertFalse(sessionFile(dir).exists())
        val status = c.statusJson()
        assertEquals(3, status.getInt("skipped_not_allowlisted"))
        assertEquals(0, status.getInt("records"))
    }

    @Test fun onlyAllowlistedAssistantPackagesAreRecorded() {
        val dir = tempDir()
        val c = core(dir, config(allowlist = setOf(pickle, chatgpt), debounceMs = 0L))
        // Banks, browsers, payment apps and system settings are not on the allowlist: auto-skip.
        for (pkg in listOf("com.kbstar.kbbank", "com.android.chrome", "com.android.settings", "com.samsung.android.spay", "com.android.vending")) {
            val d = c.onEvent(1_000L, pkg, AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED)
            assertTrue(d is CaptureDecision.Ignored)
            assertEquals("not_allowlisted", (d as CaptureDecision.Ignored).reason)
        }
        assertEquals(5, c.statusJson().getInt("skipped_not_allowlisted"))

        val a = capture(c, 2_000L, snapshot(pickle, "Pickle screen"), debounceMs = 0L)
        assertTrue(a is CaptureDecision.Captured)
        val b = capture(c, 3_000L, snapshot(chatgpt, "ChatGPT screen"), debounceMs = 0L)
        assertTrue(b is CaptureDecision.Captured)
        assertEquals(listOf(pickle, chatgpt), lines(dir).map { it.getString("pkg") })
        assertEquals(2, c.statusJson().getInt("records"))
    }

    @Test fun allowlistHelpersValidatePackagesAndRefuseSystemOrOwnPackages() {
        assertNull(AiAppAllowlist.normalize("com.android.settings"))
        assertNull(AiAppAllowlist.normalize("com.google.android.gms.persistent"))
        assertNull(AiAppAllowlist.normalize("com.android.vending"))
        assertNull(AiAppAllowlist.normalize("kr.kivilab.appbot"))
        assertNull(AiAppAllowlist.normalize("not a package"))
        assertNull(AiAppAllowlist.normalize("onlyone"))
        assertNull(AiAppAllowlist.normalize(""))
        assertNull(AiAppAllowlist.normalize(null))
        assertEquals(chatgpt, AiAppAllowlist.normalize("  Com.OpenAI.ChatGPT "))

        val added = AiAppAllowlist.add(setOf(pickle), claude)
        assertNotNull(added)
        assertEquals(setOf(claude, pickle), added)
        assertNull("a hard-denied package can never be added", AiAppAllowlist.add(added!!, "com.android.settings"))
        assertEquals(setOf(claude), AiAppAllowlist.remove(added, pickle))
        assertEquals(added, AiAppAllowlist.parse(AiAppAllowlist.store(added)))
        assertTrue(AiAppAllowlist.parse("com.android.settings,$pickle, bad name").let { it == setOf(pickle) })
        assertTrue(AiAppAllowlist.parse(null).isEmpty())
    }

    @Test fun configAllowlistIsSanitisedAndAppliesOnUpdate() {
        val dir = tempDir()
        // System packages inside the configured set are dropped; a newly added assistant package works at once.
        val c = core(dir, config(allowlist = setOf("com.android.settings", "Com.Pickle.Client"), debounceMs = 0L))
        assertEquals(setOf(pickle), c.currentConfig().allowlist)
        val skipped = c.onEvent(1_000L, "com.android.settings", AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED)
        assertTrue(skipped is CaptureDecision.Ignored)

        c.updateConfig(config(allowlist = setOf(pickle, claude), debounceMs = 0L))
        val now = capture(c, 2_000L, snapshot(claude, "Claude answer"), debounceMs = 0L)
        assertTrue(now is CaptureDecision.Captured)
        assertEquals(claude, lines(dir)[0].getString("pkg"))
    }

    // ---- debounce / dedup / seq ----------------------------------------------------------------------------------

    @Test fun tenRapidEventsCollapseToLateStableSnapshot() {
        val dir = tempDir()
        val c = core(dir, config())
        var reads = 0
        var ts = 10_000L
        var lastEventTs = ts
        repeat(10) {
            val d = c.onEvent(ts, pickle, AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED)
            assertTrue(d is CaptureDecision.Schedule)
            assertEquals(400L, (d as CaptureDecision.Schedule).delayMs)
            lastEventTs = ts
            ts += 50L
        }
        assertEquals(0, reads)

        // Mid-stream settle: a newer event re-armed the timer, so it must not read or record yet.
        val early = c.settle(lastEventTs + 399) { reads++; snapshot(pickle, "stream fragment") }
        assertTrue(early is CaptureDecision.Schedule)
        assertEquals(1L, (early as CaptureDecision.Schedule).delayMs)
        assertEquals(0, reads)
        assertFalse(sessionFile(dir).exists())

        // Quiet for the full window: the settled snapshot is read once and recorded once.
        val finalText = "The final settled answer."
        val done = c.settle(lastEventTs + 400) { reads++; snapshot(pickle, finalText) }
        assertTrue(done is CaptureDecision.Captured)
        assertEquals(1, reads)
        assertEquals(1, lines(dir).size)
        val line = lines(dir)[0]
        assertEquals(sha256(finalText), line.getString("text_sha256"))
        assertEquals(1, line.getInt("seq"))
        assertEquals(lastEventTs + 400, line.getLong("ts_ms"))
        val status = c.statusJson()
        assertEquals(1, status.getInt("records"))
        assertEquals(10, status.getInt("debounced_events"))
    }

    @Test fun duplicateHashIsSkippedChangedHashRecordedAndSeqIsMonotonic() {
        val dir = tempDir()
        val c = core(dir, config(debounceMs = 0L))
        assertTrue(capture(c, 1_000L, snapshot(pickle, "Hi"), debounceMs = 0L) is CaptureDecision.Captured)

        val same = capture(c, 2_000L, snapshot(pickle, "Hi"), debounceMs = 0L)
        assertTrue(same is CaptureDecision.Skipped)
        assertEquals("duplicate_hash", (same as CaptureDecision.Skipped).reason)

        val changed = capture(c, 3_000L, snapshot(pickle, "Hello there"), debounceMs = 0L)
        assertTrue(changed is CaptureDecision.Captured)
        assertEquals(2L, (changed as CaptureDecision.Captured).seq)

        // Back to the earlier text: the previous snapshot was "Hello there", so this is a real change again.
        val back = capture(c, 4_000L, snapshot(pickle, "Hi"), debounceMs = 0L)
        assertTrue(back is CaptureDecision.Captured)
        assertEquals(3L, (back as CaptureDecision.Captured).seq)

        assertTrue(capture(c, 5_000L, snapshot(pickle, "Hi"), debounceMs = 0L) is CaptureDecision.Skipped)
        val recorded = lines(dir)
        assertEquals(3, recorded.size)
        assertEquals(listOf(1L, 2L, 3L), recorded.map { it.getLong("seq") })
        // sha("Hi") appears twice on purpose: the hash only compares with the immediately previous snapshot.
        assertEquals(2, recorded.map { it.getString("text_sha256") }.toSet().size)
        val status = c.statusJson()
        assertEquals(3, status.getInt("records"))
        assertEquals(3, status.getInt("seq"))
        assertEquals(2, status.getInt("skipped_duplicate"))
    }

    @Test fun whitespaceOnlyChangesHashTheSameAndAreNotRecordedTwice() {
        val dir = tempDir()
        val c = core(dir, config(debounceMs = 0L))
        assertTrue(capture(c, 1_000L, snapshot(pickle, "Hello  world"), debounceMs = 0L) is CaptureDecision.Captured)
        val spaced = capture(c, 2_000L, snapshot(pickle, "  Hello \n world "), debounceMs = 0L)
        assertTrue(spaced is CaptureDecision.Skipped)
        assertEquals("duplicate_hash", (spaced as CaptureDecision.Skipped).reason)
        assertTrue(capture(c, 3_000L, snapshot(pickle, "Hello world!"), debounceMs = 0L) is CaptureDecision.Captured)
        assertEquals(sha256("Hello world"), lines(dir)[0].getString("text_sha256"))
    }

    @Test fun nonWindowEventsAreIgnoredAndArmNothing() {
        val dir = tempDir()
        val c = core(dir, config())
        val d = c.onEvent(1_000L, pickle, "view_clicked")
        assertTrue(d is CaptureDecision.Ignored)
        assertEquals("event_type", (d as CaptureDecision.Ignored).reason)
        assertEquals(1, c.statusJson().getInt("skipped_event_type"))
        val s = c.settle(2_000L) { snapshot(pickle, "x") }
        assertTrue(s is CaptureDecision.Ignored)
        assertEquals("no_pending", (s as CaptureDecision.Ignored).reason)
        assertFalse(sessionFile(dir).exists())

        // Android constant names are accepted as aliases.
        assertTrue(c.onEvent(3_000L, pickle, "TYPE_WINDOW_STATE_CHANGED") is CaptureDecision.Schedule)
    }

    @Test fun disablingClearsPendingDebounceAndDuplicateMemory() {
        val dir = tempDir()
        val c = core(dir, config(debounceMs = 0L))
        assertTrue(capture(c, 1_000L, snapshot(pickle, "same text"), debounceMs = 0L) is CaptureDecision.Captured)

        // Arm a debounce, then turn the switch off before it fires.
        assertTrue(c.onEvent(2_000L, pickle, AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED) is CaptureDecision.Schedule)
        c.updateConfig(config(enabled = false, debounceMs = 0L))
        val off = c.settle(9_000L) { snapshot(pickle, "should not record") }
        assertTrue(off is CaptureDecision.Ignored)
        assertEquals(1, lines(dir).size)

        // Re-enabling starts fresh: the earlier identical text records again with the next seq.
        c.updateConfig(config(enabled = true, debounceMs = 0L))
        val again = capture(c, 10_000L, snapshot(pickle, "same text"), debounceMs = 0L)
        assertTrue(again is CaptureDecision.Captured)
        assertEquals(2L, (again as CaptureDecision.Captured).seq)
    }

    @Test fun snapshotOfNonAllowlistedRootIsSkippedButUnknownPackageKeepsPending() {
        val dir = tempDir()
        val c = core(dir, config(debounceMs = 0L))
        val foreign = capture(c, 1_000L, snapshot("com.android.settings", "Settings"), pkg = pickle, debounceMs = 0L)
        assertTrue(foreign is CaptureDecision.Skipped)
        assertEquals("not_allowlisted", (foreign as CaptureDecision.Skipped).reason)
        assertEquals(1, c.statusJson().getInt("skipped_not_allowlisted"))
        assertFalse(sessionFile(dir).exists())

        // Some WebView windows report no package: the allowlisted event package stays in force.
        val unknown = capture(c, 2_000L, snapshot(null, "WebView answer"), pkg = pickle, debounceMs = 0L)
        assertTrue(unknown is CaptureDecision.Captured)
        assertEquals(pickle, lines(dir)[0].getString("pkg"))
    }

    // ---- privacy guards ------------------------------------------------------------------------------------------

    @Test fun secureWindowIsSkippedAndRecordsZeroBytes() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, debounceMs = 0L))
        val d = capture(c, 1_000L, snapshot(pickle, "SECRET-CARD-4242", "1234-5678", secure = true), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Skipped)
        assertEquals("secure_window", (d as CaptureDecision.Skipped).reason)
        assertFalse(sessionFile(dir).exists())
        assertEquals(0L, dirBytes(dir))
        val status = c.statusJson()
        assertEquals(1, status.getInt("skipped_secure"))
        assertEquals(1, status.getInt("skipped_secure_window"))
        assertEquals(0, status.getInt("records"))
    }

    @Test fun passwordFieldIsSkippedAndSecretIsNeverWritten() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, debounceMs = 0L))
        val snap = ScreenSnapshot(pickle, 3, false, listOf(
            A11yScreenNode(text = "Sign in"),
            A11yScreenNode(text = "hunter2-secret", password = true, editable = true),
        ))
        val d = capture(c, 1_000L, snap, debounceMs = 0L)
        assertTrue(d is CaptureDecision.Skipped)
        assertEquals("password_field", (d as CaptureDecision.Skipped).reason)
        assertFalse(sessionFile(dir).exists())
        assertEquals(0L, dirBytes(dir))
        assertEquals(1, c.statusJson().getInt("skipped_password_field"))
        assertEquals(1, c.statusJson().getInt("skipped_secure"))
    }

    @Test fun otpPaymentAndAuthScreensAreSkippedWhileLongProseIsContent() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, debounceMs = 0L))
        val sensitiveNodes = listOf(
            listOf(A11yScreenNode(text = "123456", id = "com.chat.app:id/otp_input")),
            listOf(A11yScreenNode(text = "인증번호")),
            listOf(A11yScreenNode(text = "카드 번호")),
            listOf(A11yScreenNode(text = "Card number")),
            listOf(A11yScreenNode(desc = "Verification code")),
        )
        for ((i, nodes) in sensitiveNodes.withIndex()) {
            val d = capture(c, 1_000L + i, ScreenSnapshot(pickle, 1, false, nodes), debounceMs = 0L)
            assertTrue("case $i: $d", d is CaptureDecision.Skipped)
        }
        assertEquals(5, c.statusJson().getInt("skipped_sensitive_screen"))
        assertEquals(5, c.statusJson().getInt("skipped_secure"))
        assertFalse(sessionFile(dir).exists())

        // Long chat prose that merely mentions a sensitive word is still normal content.
        val prose = "Payment options and how subscriptions renew are explained in the help article above."
        val d = capture(c, 9_000L, snapshot(pickle, prose), debounceMs = 0L)
        assertTrue("long prose should record, got $d", d is CaptureDecision.Captured)
        assertEquals(1, lines(dir).size)
        assertEquals(prose, lines(dir)[0].getString("summary_text"))
    }

    @Test fun emptySnapshotAndMissingTreeAreSkipped() {
        val dir = tempDir()
        val c = core(dir, config(debounceMs = 0L))
        val empty = capture(c, 1_000L, snapshot(pickle, "", "  ", "• •"), debounceMs = 0L)
        assertTrue(empty is CaptureDecision.Skipped)
        assertEquals("empty_snapshot", (empty as CaptureDecision.Skipped).reason)

        assertTrue(c.onEvent(2_000L, pickle, AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED) is CaptureDecision.Schedule)
        val noTree = c.settle(2_000L) { null }
        assertTrue(noTree is CaptureDecision.Skipped)
        assertEquals("no_tree", (noTree as CaptureDecision.Skipped).reason)
        assertFalse(sessionFile(dir).exists())
        assertEquals(1, c.statusJson().getInt("skipped_empty"))
        assertEquals(1, c.statusJson().getInt("skipped_no_tree"))
    }

    // ---- modes, schema, status ---------------------------------------------------------------------------------

    @Test fun metadataOnlyModeWritesNoScreenText() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.METADATA_ONLY, debounceMs = 0L))
        val d = capture(c, 1_000L, snapshot(pickle, "My draft sentence UNIQUE123"), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Captured)
        assertFalse((d as CaptureDecision.Captured).summaryWritten)

        val raw = sessionFile(dir).readText()
        assertFalse(raw.contains("UNIQUE123"))
        assertFalse(raw.contains("summary_text"))
        val line = lines(dir)[0]
        assertEquals("wk_a11y_session/v1", line.getString("schema"))
        assertEquals(1_000L, line.getLong("ts_ms"))
        assertEquals(pickle, line.getString("pkg"))
        assertEquals("window_content_changed", line.getString("event_type"))
        assertEquals(1L, line.getLong("seq"))
        assertEquals(sha256("My draft sentence UNIQUE123"), line.getString("text_sha256"))
        assertEquals(1, line.getInt("node_count"))
        assertEquals(false, line.getBoolean("truncated"))
        assertFalse(line.has("summary_text"))
    }

    @Test fun summaryModeWritesCollapsedDedupedBoundedTextWithoutInputValues() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, maxSummaryChars = 80, debounceMs = 0L))
        val nodes = listOf(
            A11yScreenNode(text = "  Hello \n\n  world  "),
            A11yScreenNode(text = "Hello world"),
            A11yScreenNode(text = "", desc = ""),
            A11yScreenNode(text = "• • •"),
            A11yScreenNode(text = "Typed draft never recorded", editable = true),
            A11yScreenNode(text = "말줄임\u200B\u200B공백   축약"),
            A11yScreenNode(desc = "Answer text that is long enough to push the summary past the eighty character cap easily"),
        )
        val d = capture(c, 2_000L, ScreenSnapshot(pickle, 7, false, nodes), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Captured)
        assertTrue((d as CaptureDecision.Captured).truncated)
        val line = lines(dir)[0]
        val summary = line.getString("summary_text")
        assertTrue(line.getBoolean("truncated"))
        assertEquals(80, summary.length)
        assertFalse("editable field values are never read", summary.contains("Typed draft"))
        assertEquals(1, summary.split("Hello world").size - 1)
        assertFalse(summary.contains("•"))
        assertFalse(summary.contains("  "))
        assertTrue(summary.startsWith("Hello world\n말줄임 공백 축약\nAnswer text"))
        assertEquals(nodes.size, line.getInt("node_count"))
        assertTrue((d as CaptureDecision.Captured).summaryWritten)
    }

    @Test fun summaryThatFitsIsExactAndUntruncatedWhileAdapterTruncationIsCarried() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, maxSummaryChars = 200, debounceMs = 0L))
        val nodes = listOf(
            A11yScreenNode(text = "  Hello   world  "),
            A11yScreenNode(text = "Hello world"),
            A11yScreenNode(text = "•"),
            A11yScreenNode(text = "draft", editable = true),
            A11yScreenNode(desc = "Second line"),
        )
        val d = capture(c, 1_000L, ScreenSnapshot(pickle, 4, false, nodes, truncated = false), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Captured)
        val line = lines(dir)[0]
        assertEquals("Hello world\nSecond line", line.getString("summary_text"))
        assertFalse(line.getBoolean("truncated"))

        // Adapter walk hit its node budget: the flag is recorded even when the text fits.
        val d2 = capture(c, 2_000L, ScreenSnapshot(pickle, 5, false, listOf(A11yScreenNode(text = "Changed text")), truncated = true), debounceMs = 0L)
        assertTrue(d2 is CaptureDecision.Captured)
        assertTrue(lines(dir)[1].getBoolean("truncated"))
    }

    @Test fun webViewHeavyAppWithBlankAndRepeatedNodesNormalisesToStableSummary() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, allowlist = setOf(chatgpt), maxSummaryChars = 300, debounceMs = 0L))
        val nodes = ArrayList<A11yScreenNode>()
        repeat(150) { nodes.add(A11yScreenNode(text = "")) }
        repeat(100) { nodes.add(A11yScreenNode(text = "Message")) }
        repeat(100) { nodes.add(A11yScreenNode(text = "\u200B • \u00A0")) }
        nodes.add(A11yScreenNode(text = "Explain   why the   sky is blue"))
        nodes.add(A11yScreenNode(text = "The sky looks blue because of Rayleigh scattering."))
        nodes.add(A11yScreenNode(text = "Message", desc = "Send message"))
        val d = capture(c, 1_000L, ScreenSnapshot(chatgpt, 9, false, nodes), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Captured)
        val line = lines(dir)[0]
        val summary = line.getString("summary_text")
        assertEquals("Message\nExplain why the sky is blue\nThe sky looks blue because of Rayleigh scattering.\nSend message", summary)
        assertFalse(line.getBoolean("truncated"))
        assertEquals(353, line.getInt("node_count"))
        assertTrue(c.statusJson().getJSONArray("allowlist").let { it.length() == 1 && it.getString(0) == chatgpt })
    }

    @Test fun statusJsonCarriesCountersButNeverScreenTextOrHash() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, debounceMs = 0L))
        capture(c, 1_000L, snapshot(pickle, "UNIQUE-SECRET-777"), debounceMs = 0L)
        capture(c, 2_000L, snapshot(pickle, "UNIQUE-SECRET-777"), debounceMs = 0L)
        capture(c, 3_000L, snapshot(pickle, "CHANGED-TEXT-888"), debounceMs = 0L)
        val hash = lines(dir)[0].getString("text_sha256")
        val status = c.statusJson()
        val text = status.toString()
        assertFalse(text.contains("UNIQUE-SECRET-777"))
        assertFalse(text.contains("CHANGED-TEXT-888"))
        assertFalse(text.contains("summary_text"))
        assertFalse(text.contains(hash))
        assertEquals("wk_a11y_session/v1", status.getString("schema"))
        assertEquals("summary", status.getString("mode"))
        assertEquals(0L, status.getLong("debounce_ms"))
        assertEquals(2, status.getInt("records"))
        assertEquals(2, status.getInt("seq"))
        assertEquals(1, status.getInt("skipped_duplicate"))
        assertFalse(status.getBoolean("contentIncluded"))
        assertTrue(status.getBoolean("localOnly"))
        assertTrue(status.getLong("file_bytes") > 0L)
    }

    // ---- bounded writer ------------------------------------------------------------------------------------------

    @Test fun fileSizeCapRotatesAndBoundsTotalBytes() {
        val dir = tempDir()
        val maxBytes = 600L
        val c = core(dir, config(maxFileBytes = maxBytes, maxRotatedFiles = 2, debounceMs = 0L))
        for (i in 1..30) {
            val d = capture(c, 1_000L * i, snapshot(pickle, "message number $i unique-$i"), debounceMs = 0L)
            assertTrue("record $i: $d", d is CaptureDecision.Captured)
        }
        val current = sessionFile(dir)
        val rot1 = File(dir, "${current.name}.1")
        val rot2 = File(dir, "${current.name}.2")
        assertTrue(current.exists())
        assertTrue(rot1.exists())
        assertTrue(rot2.exists())
        assertFalse(File(dir, "${current.name}.3").exists())
        assertTrue("current ${current.length()}", current.length() <= maxBytes)
        assertTrue("rot1 ${rot1.length()}", rot1.length() <= maxBytes)
        assertTrue("rot2 ${rot2.length()}", rot2.length() <= maxBytes)
        val total = current.length() + rot1.length() + rot2.length()
        assertTrue("total $total", total <= maxBytes * 3)

        val status = c.statusJson()
        assertEquals(30, status.getInt("records"))
        assertEquals(30, status.getInt("seq"))
        assertEquals(2, status.getInt("rotated_files"))
        // Each surviving file holds complete JSON lines with strictly increasing seq.
        for (f in listOf(rot2, rot1, current)) {
            val seqs = f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { JSONObject(it).getLong("seq") }
            assertTrue(seqs.isNotEmpty())
            assertEquals(seqs.sorted(), seqs)
            assertEquals(seqs.toSet().size, seqs.size)
        }
        // The newest line on disk is the last snapshot (seq 30).
        assertEquals(30L, lines(dir).last().getLong("seq"))
        assertEquals(28L, rot1.readLines().last().let { JSONObject(it).getLong("seq") })
    }

    @Test fun oversizedLineIsRefusedAndCountersShowTheFailure() {
        val dir = tempDir()
        val c = core(dir, config(mode = AiAppCaptureMode.SUMMARY, maxSummaryChars = 400, maxFileBytes = 120, debounceMs = 0L))
        val d = capture(c, 1_000L, snapshot(pickle, "x".repeat(100)), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Skipped)
        assertEquals("write_failed", (d as CaptureDecision.Skipped).reason)
        assertFalse(sessionFile(dir).exists())
        val status = c.statusJson()
        assertEquals(1, status.getInt("write_failures"))
        assertEquals(0, status.getInt("records"))
        assertEquals(0, status.getInt("seq"))
    }

    @Test fun initialSeqContinuesFromTheLastLineOnDisk() {
        val dir = tempDir()
        val first = core(dir, config(debounceMs = 0L))
        capture(first, 1_000L, snapshot(pickle, "one"), debounceMs = 0L)
        capture(first, 2_000L, snapshot(pickle, "two"), debounceMs = 0L)
        assertEquals(2L, first.statusJson().getLong("seq"))

        // A new process builds a new core over the same directory: seq keeps increasing.
        val writer = AiAppSessionJsonlWriter(dir)
        assertEquals(2L, writer.lastSeq())
        val second = AiAppSessionCaptureCore(writer, config(debounceMs = 0L), writer.lastSeq())
        val d = capture(second, 3_000L, snapshot(pickle, "three"), debounceMs = 0L)
        assertTrue(d is CaptureDecision.Captured)
        assertEquals(3L, (d as CaptureDecision.Captured).seq)
        assertEquals(listOf(1L, 2L, 3L), lines(dir).map { it.getLong("seq") })
    }
}
