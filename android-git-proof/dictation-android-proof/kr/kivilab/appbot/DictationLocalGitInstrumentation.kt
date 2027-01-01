package kr.kivilab.appbot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import kr.kivilab.appbot.ui.PrivateDictationArchive
import org.json.JSONObject

/** Test APK only; never package a fixture in the app or grant microphone access. */
class DictationLocalGitInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val app = targetContext
            check(app.packageName == "kr.kivilab.appbot.debug")
            check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            check(Build.HARDWARE in listOf("ranchu", "goldfish")) { "Disposable emulator only" }
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            val privateRoot = app.noBackupFilesDir.canonicalFile
            val repo = File(privateRoot, "dictation-private-history.git")
            check(!repo.exists() && !File(privateRoot, "dictation-transcript-v1.db").exists()) {
                "Fresh synthetic test data only; refuse any pre-existing transcript or history"
            }
            proveStableSnapshot(app)
            PrivateDictationArchive.open(app).use { db ->
                check(db.appendFinal("fixture-a", 1, 1, "synthetic original", false))
                check(db.appendFinal("fixture-b", 1, 2, "synthetic original", false))
                check(db.appendFinal("fixture-c", 1, 3, "unconfirmed synthetic", false))
                check(db.saveEdit("fixture-a", 1, 0, "synthetic corrected"))
                check(db.saveEdit("fixture-b", 1, 0, "synthetic corrected"))
            }
            // Connect the accessibility test service before Compose first creates its semantics tree.
            // UiAutomation does not necessarily report view IDs unless explicitly requested.
            val automation = uiAutomation
            val info = automation.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            automation.serviceInfo = info
            check(automation.serviceInfo.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
            proveLiveProgressRow(app)
            // Exercise the actual app records screen and confirmation controls, not a direct save call.
            val main = startActivitySync(Intent().setClassName(app, "kr.kivilab.appbot.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("debug_force_consent", true).putExtra("debug_skip_first_setup", true))
            // Even if the resource ID is missing in this emulator's accessibility tree, only
            // the actual localized consent action inside the verified target app is acceptable.
            click("consent_continue_button", timeout = 45_000)
            find("home_dictation_open", timeout = 30_000)
            proveForcedConsentCountsOnce(main)
            DictationActualGuideProof(this).run()
            click("home_dictation_open", timeout = 30_000)
            find("기기 내 Git 저장")
            proveCompactRows()
            check(!repo.exists())
            click("기기 내 Git 저장")
            find("현재 속삭속기 기록 저장")
            check(!repo.exists())
            click("취소")
            find("기기 내 Git 저장")
            check(!repo.exists()) { "Cancel must not create a repository" }
            confirmSave()
            find("기기 내 Git 저장 완료")
            val first = head(repo)
            check(repo.canonicalFile.parentFile == privateRoot)
            check(File(repo, "HEAD").readText().trim() == "ref: refs/heads/local")
            check(!File(repo, ".git").exists() && !File(repo, "index").exists())
            val config = File(repo, "config").readText()
            check(!config.contains("[remote", ignoreCase = true) && !config.contains("url =", ignoreCase = true))
            check(!File(privateRoot, "wk-owner-git").exists())
            check(!File(app.filesDir, repo.name).exists())
            val initial = blobs(repo, first)
            check(initial.keys == setOf("transcript.jsonl", "review-candidates.jsonl"))
            val rows = jsonl(initial.getValue("transcript.jsonl"))
            check(rows.size == 3)
            check(rows.count { it.getString("original") == "synthetic original" &&
                it.getString("corrected") == "synthetic corrected" } == 2)
            check(rows.single { it.getString("session") == "fixture-c" }.isNull("corrected"))
            val review = jsonl(initial.getValue("review-candidates.jsonl")).single()
            check(review.getString("policy") == "review_only" && review.getInt("distinctSessions") == 2)
            confirmSave()
            find("이미 같은 내용이 저장돼 있어요")
            check(head(repo) == first) { "Identical saves must not create extra commits" }
            // Reopen SQLite; an explicit additional owner correction conflicts with the first pair.
            PrivateDictationArchive.openExisting(app)!!.use { db ->
                check(db.saveEdit("fixture-b", 1, 1, "conflicting synthetic correction"))
            }
            confirmSave()
            find("기기 내 Git 저장 완료")
            val second = head(repo)
            check(second != first)
            check(commitText(repo, second).lineSequence().any { it == "parent $first" })
            val now = blobs(repo, second)
            check(jsonl(now.getValue("review-candidates.jsonl")).isEmpty())
            check(jsonl(now.getValue("transcript.jsonl")).any {
                it.getString("corrected") == "conflicting synthetic correction" })
            // Re-read actual prior Git objects; old versions still retain their text after SQLite edits.
            check(blobs(repo, first) == initial)
            proveStreamingSave(app, repo, second)
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            result.putString("stream", "\nPASS: local archive owner confirmation, cancel, real Android JNI Git object reopen, duplicate, history, review-only, privacy\nPASS: actual Android WAL snapshot writer progress and streamed >16MiB local Git commit\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "\nFAIL: local archive proof: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    /** Android recreates a screen at any time (theme, font size, memory). The forced consent is one CI request: after the
     * consent was given it must not come back with the same launch intent (main run 52968597839 met the consent screen later). */
    private fun proveForcedConsentCountsOnce(main: Activity) {
        val monitor = addMonitor("kr.kivilab.appbot.MainActivity", null, false)
        runOnMainSync { main.recreate() }
        check(monitor.waitForActivityWithTimeout(30_000) != null) { "MainActivity was not recreated" }
        removeMonitor(monitor)
        waitForIdleSync()
        find("home_dictation_open", timeout = 30_000)
    }

    // Synthetic data spans multiple Android CursorWindows; a separate SQLite writer
    // must wait until the entire explicit snapshot has finished reading.
    private fun proveStableSnapshot(app: android.content.Context) {
        val count = 1600
        val body = "x".repeat(3990)
        PrivateDictationArchive.open(app).use { db ->
            for (i in 0 until count) check(db.appendFinal("z-window-fixture", i.toLong(), i.toLong(), body, false))
        }
        val started = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val observed = ArrayList<Long>(count)
        val separate = PrivateDictationArchive.openExisting(app)!!
        val writer = Thread {
            try {
                separate.use {
                    started.countDown()
                    check(it.appendFinal("a-window-fixture", 1, 1, "concurrent synthetic", false))
                }
            } catch (e: Throwable) { failure.set(e) }
            finally { finished.countDown() }
        }
        try {
            PrivateDictationArchive.openExisting(app)!!.use { reader ->
                reader.forEachSnapshotEntry { e ->
                    if (observed.isEmpty()) {
                        writer.start()
                        check(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        check(!finished.await(750, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            "Concurrent writer finished before the snapshot transaction closed"
                        }
                    }
                    check(e.session() == "z-window-fixture")
                    check(e.original() == body && e.revision() == 0L)
                    observed.add(e.sequence())
                }
            }
            check(observed == (0 until count).map { it.toLong() }) {
                "Snapshot skipped or duplicated rows across CursorWindow"
            }
            check(finished.await(15, java.util.concurrent.TimeUnit.SECONDS))
            failure.get()?.let { throw it }
            PrivateDictationArchive.openExisting(app)!!.use { db ->
                check(db.deleteSession("a-window-fixture") == 1)
                check(db.deleteSession("z-window-fixture") == count)
            }
        } finally {
            if (writer.state == Thread.State.NEW) separate.close()
            else if (writer.isAlive) writer.join(15000)
        }
    }

    // Measure the actual Compose text-row pitch, not a fixed pixel screenshot.
    // These are the three short synthetic archive rows seeded above, never owner data.
    /** Real Android SQLite WAL copy and UI-confirmed stream commit beyond the old
     * 16MiB bound. Only disposable synthetic text, never microphone captures. */
    private fun proveStreamingSave(app: android.content.Context, repo: File, second: String) {
        click("기기 내 Git 저장")
        find("현재 속삭속기 기록 저장")
        val text = "b".repeat(3990)
        val total = 4500
        PrivateDictationArchive.openExisting(app)!!.use { db ->
            for (i in 0 until total) check(db.appendFinal("stream-bulk", i.toLong(), 10000L+i, text, false))
        }
        val privateRoot = app.noBackupFilesDir.canonicalFile
        val stage = File(privateRoot, ".dictation-stage-android-proof")
        check(stage.mkdir())
        val ready = java.util.concurrent.CountDownLatch(1)
        val copyStarted = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val times = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val writer = Thread {
            try {
                PrivateDictationArchive.openExisting(app)!!.use { db ->
                    var n = 0L
                    while (!stop.get()) {
                        check(db.appendFinal("stream-concurrent", n, 20000+n, "synthetic writer", false))
                        times.add(System.nanoTime()); n++
                        if (n == 1L) {
                            ready.countDown()
                            // Seed the snapshot, then release the writer exactly when
                            // the first measured copy begins, not on an arbitrary timer.
                            check(copyStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        }
                        Thread.yield()
                    }
                }
            } catch (t: Throwable) { error.set(t); ready.countDown() }
        }
        writer.start()
        var selected: File? = null
        val measurements = mutableListOf<String>()
        try {
            check(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
            error.get()?.let { throw it }
            // A fast copy and the emulator scheduler may miss a writer's commit even
            // with separate WAL connections. Use fresh bounded attempts, not a weaker
            // pass based on commits before/after the copy. Any product error fails now.
            for (attempt in 1..5) {
                val candidate = File(stage, "proof-$attempt.sqlite")
                val from = System.nanoTime()
                copyStarted.countDown()
                check(PrivateDictationArchive.copyForLocalGit(app, candidate) == PrivateDictationArchive.SnapshotResult.COPIED)
                val to = System.nanoTime()
                error.get()?.let { throw it }
                val concurrent = synchronized(times) { times.count { it in from..to } }
                measurements += "attempt=$attempt durationMs=${(to-from)/1_000_000} writerCommits=$concurrent"
                if (concurrent > 0) {
                    selected = candidate
                    break
                }
                check(candidate.delete())
            }
        } finally {
            stop.set(true); copyStarted.countDown(); writer.join(15_000)
        }
        check(!writer.isAlive)
        error.get()?.let { throw it }
        val snapshot = checkNotNull(selected) {
            "No writer commit while Android WAL snapshot active; ${measurements.joinToString("; ")}"
        }
        android.util.Log.i("DictationLocalGitProof", "Measured WAL overlap: ${measurements.joinToString("; ")}")
        var bulk = 0
        var seq = 0L
        PrivateDictationArchive.openLocalGitSnapshot(snapshot)!!.use { db ->
            db.forEachImmutableSnapshotEntry(null) { row ->
                when (row.session()) {
                    "stream-bulk" -> { check(row.sequence() == bulk.toLong() && row.original() == text); bulk++ }
                    "stream-concurrent" -> { check(row.sequence() == seq); seq++ }
                }
            }
        }
        check(bulk == total && seq >= 1 && seq <= times.size)
        check(stage.deleteRecursively())
        // While the same owner confirmation stayed open, live timeline refresh
        // followed thousands of newly appended rows. No new dialog/tap and no
        // commit are allowed until the original explicit Save action.
        check(head(repo) == second) { "Live refresh must not confirm or save by itself" }
        find("현재 속삭속기 기록 저장")
        click("저장")
        val deadline = SystemClock.uptimeMillis() + 90_000
        var third = head(repo)
        while (third == second && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(200); third = head(repo)
        }
        check(third != second) { "Full streamed snapshot did not create a Git commit" }
        check(commitText(repo, third).lineSequence().any { it == "parent $second" })
        val tree = commitText(repo, third).lineSequence().first { it.startsWith("tree ") }.substringAfter("tree ")
        val data = body(repo, tree, "tree")
        var p = 0
        var transcriptOid: String? = null
        while (p < data.size) {
            val start = p
            while (p < data.size && data[p] != 0.toByte()) p++
            check(p + 21 <= data.size)
            val name = String(data, start, p-start, Charsets.UTF_8).removePrefix("100644 ")
            if (name == "transcript.jsonl") transcriptOid = textOid(data.copyOfRange(p+1,p+21))
            p+=21
        }
        val oid = checkNotNull(transcriptOid)
        var bytes = 0L; var lines = 0L
        val digest = MessageDigest.getInstance("SHA-1")
        InflaterInputStream(File(repo, "objects/${oid.take(2)}/${oid.drop(2)}").inputStream()).use { stream ->
            val header = java.io.ByteArrayOutputStream()
            while (true) { val c = stream.read(); check(c >= 0); digest.update(c.toByte()); if (c == 0) break; header.write(c); check(header.size() <= 64) }
            val expected = header.toString("UTF-8").removePrefix("blob ").toLong()
            var bulkSeen = 0L
            var writerSeen = 0L
            java.security.DigestInputStream(stream, digest).bufferedReader(Charsets.UTF_8).useLines { records ->
                records.forEach { line ->
                    val row = JSONObject(line)
                    when (row.getString("session")) {
                        "stream-bulk" -> {
                            check(row.getLong("sequence") == bulkSeen && row.getString("original") == text)
                            bulkSeen++
                        }
                        "stream-concurrent" -> {
                            check(row.getLong("sequence") == writerSeen && row.getString("original") == "synthetic writer")
                            writerSeen++
                        }
                    }
                    bytes += line.toByteArray(Charsets.UTF_8).size + 1L
                    lines++
                }
            }
            check(bulkSeen == total.toLong() && writerSeen == times.size.toLong())
            check(bytes == expected && bytes > 16L*1024*1024)
        }
        check(textOid(digest.digest()) == oid)
        check(lines == total.toLong() + times.size + 3)
        val cleanupDeadline = SystemClock.uptimeMillis() + 10_000
        while (app.noBackupFilesDir.listFiles()?.any { it.name.startsWith(".dictation-stage-") } == true &&
            SystemClock.uptimeMillis() < cleanupDeadline) SystemClock.sleep(100)
        check(app.noBackupFilesDir.listFiles()?.none { it.name.startsWith(".dictation-stage-") } == true)
        android.util.Log.i("DictationLocalGitProof", "PASS actual Android WAL writer concurrent and streamed archive bytes=$bytes")
    }

    // Exercise the exact production Compose row in a debug-only synthetic fixture.
    // The fixture never runs ASR/capture and this is a UI proof, not real mic evidence.
    private fun proveLiveProgressRow(app: android.content.Context) {
        // Android may recreate the fixture at any time; the monitor always knows the screen that is alive now.
        val screens = addMonitor("kr.kivilab.appbot.DebugDictationProgressFixtureActivity", null, false)
        val fixture = startActivitySync(Intent().setClassName(app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // Visible text is words and code only; the status words must still be said by the row (stateDescription).
        fun assertRow(prefix: String, code: String, vararg said: String): Rect {
            val until = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < until) {
                val root = uiAutomation.rootInActiveWindow
                if (owned(root)) {
                    val row = nodes(root).firstOrNull {
                        owned(it) && it.isVisibleToUser &&
                            (it.viewIdResourceName?.substringAfterLast('/') == "local_dictation_live_progress" ||
                                (it.stateDescription?.toString()?.contains("음향 속기 코드") == true ||
                                    it.stateDescription?.toString() == "대기 중"))
                    }
                    if (row != null) {
                        val subtree = nodes(row).filter { owned(it) && it.isVisibleToUser }.toList()
                        val texts = subtree.mapNotNull { it.text?.toString()?.trim() }
                        if ((prefix in texts && code in texts) || texts.any {
                                it == "$prefix$code" || it == "$prefix $code" || it == "$prefix, $code"
                            }) {
                            if (prefix.isNotEmpty()) {
                                val label = subtree.single { it.viewIdResourceName?.substringAfterLast('/') ==
                                    "local_dictation_live_speaker_label" }
                                check(label.text?.toString()?.trim() == prefix)
                                check(Rect().also(label::getBoundsInScreen).left ==
                                    Rect().also(row::getBoundsInScreen).left)
                            }
                            check(subtree.none { it.isEditable || it.isClickable ||
                                it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK ||
                                    action.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }) {
                                "A progress row must not offer edit/click actions"
                            }
                            val state = row.stateDescription?.toString().orEmpty()
                            check(said.all { it in state }) { "The row no longer says its status words" }
                            return Rect().also(row::getBoundsInScreen)
                        }
                    }
                }
                SystemClock.sleep(100)
            }
            error("Expected exact synthetic acoustic prefix and feature code")
        }
        try {
            val initial = assertRow("언논 1 :", "(=AQ)", "미확정 음향")
            fun sameSlot(bounds: Rect) {
                check(bounds.top == initial.top && bounds.height() == initial.height()) {
                    "Live slot moved or changed height"
                }
            }
            click("fixture VAD transition")
            sameSlot(assertRow("언논 1 :", "(=Aw)"))
            click("fixture show mono evidence")
            sameSlot(assertRow("언논 1 :", "(=AQ)", "미확정 음향", "공간 미확정"))
            click("fixture processing empty")
            sameSlot(assertRow("언논 1 :", "(속기 중)…"))
            click("fixture clear progress")
            sameSlot(assertRow("언논 1 :", "(대기 중)…"))
            click("fixture stop capture")
            val clearUntil = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < clearUntil) {
                val root = uiAutomation.rootInActiveWindow
                if (owned(root)) {
                    val visible = nodes(root).filter { owned(it) && it.isVisibleToUser }.toList()
                    if (visible.any { it.viewIdResourceName?.substringAfterLast('/') == "fixture_clear_progress" ||
                            it.text?.toString() == "fixture clear progress" } &&
                        visible.none { it.viewIdResourceName?.substringAfterLast('/') == "local_dictation_live_progress" ||
                            it.viewIdResourceName?.substringAfterLast('/') == "local_dictation_live_speaker_label" ||
                            it.text?.toString()?.contains("언논 1 : (=") == true ||
                            it.text?.toString()?.contains("미확정 음향 : =") == true ||
                            it.text?.toString()?.contains("(대기 중)…") == true }) {
                        click("fixture shadow samples")
                        for (theme in listOf("light", "dark", "large")) {
                            val plain = find("shadow_plain_$theme")
                            val shaded = find("shadow_applied_$theme")
                            check(plain.text?.toString() == "익명 : 한글 ABC!" &&
                                shaded.text?.toString() == plain.text?.toString())
                            val a = Rect().also(plain::getBoundsInScreen)
                            val b = Rect().also(shaded::getBoundsInScreen)
                            check(a.height() > 0 && a.height() == b.height() && a.width() == b.width()) {
                                "Decorative shadow changed text layout ($theme)"
                            }
                        }
                        click("fixture source rows")
                        fun checkSource(tag: String, prefix: String, body: String, vararg said: String): Rect {
                            val deadline = SystemClock.uptimeMillis() + 15_000
                            while (SystemClock.uptimeMillis() < deadline) {
                                val root = uiAutomation.rootInActiveWindow
                                val row = nodes(root).firstOrNull {
                                    owned(it) && it.isVisibleToUser &&
                                        it.viewIdResourceName?.substringAfterLast('/') == "fixture_source_$tag"
                                }
                                if (row != null) {
                                    val tree = nodes(row).filter { owned(it) && it.isVisibleToUser }.toList()
                                    val texts = tree.mapNotNull { it.text?.toString()?.trim() }
                                    if ((prefix in texts && body in texts) || texts.any {
                                            it == "$prefix$body" || it == "$prefix $body" || it == "$prefix, $body"
                                        }) {
                                        if (prefix.isNotEmpty()) {
                                            val label = tree.single { it.viewIdResourceName?.substringAfterLast('/') ==
                                                "local_dictation_live_speaker_label" }
                                            check(label.text?.toString()?.trim() == prefix)
                                            check(Rect().also(label::getBoundsInScreen).left ==
                                                Rect().also(row::getBoundsInScreen).left)
                                        }
                                        check(tree.none { it.isEditable || it.isClickable || it.actionList.any { action ->
                                            action.id == AccessibilityNodeInfo.ACTION_SET_TEXT ||
                                                action.id == AccessibilityNodeInfo.ACTION_CLICK
                                        } })
                                        // The status words sit on the row itself, not in its visible text.
                                        val state = tree.joinToString(" ") { it.stateDescription?.toString().orEmpty() }
                                        check(said.all { it in state }) { "Source row no longer says its status ($tag)" }
                                        return Rect().also(row::getBoundsInScreen)
                                    }
                                }
                                SystemClock.sleep(100)
                            }
                            error("Expected exact synthetic source row ($tag)")
                        }
                        val first = checkSource("a", "언논 1 :", "(=AQ)")
                        // The active b producer supplies its own ▃ acoustic feature alongside text.
                        // Keep exact text+canonical Base64 equality; it must not take a's token.
                        val second = checkSource("b", "언논 2 :", "둘째 테스트 (=Aw)")
                        val unknown = checkSource("unknown", "언논 1 :", "(=BA)", "음향 수집 중", "인식 중", "미확정 음향")
                        check(first.top < second.top && second.top < unknown.top)
                        click("fixture update first")
                        check(checkSource("a", "언논 1 :", "(=AQI)") == first)
                        check(checkSource("b", "언논 2 :", "둘째 테스트 (=Aw)") == second)
                        check(checkSource("unknown", "언논 1 :", "(=BA)", "음향 수집 중", "인식 중", "미확정 음향") == unknown)
                        click("fixture text and token swap")
                        check(checkSource("a", "언논 1 :", "첫째 테스트 " + "아주 긴 발언 ".repeat(12).trim() + " (=AQI)") == first)
                        check(checkSource("b", "언논 2 :", "(=Aw)") == second)
                        check(checkSource("unknown", "언논 1 :", "(=BA)", "음향 수집 중", "인식 중", "미확정 음향") == unknown)
                        click("fixture first token gap")
                        check(checkSource("a", "언논 1 :", "(대기 중)…") == first)
                        check(checkSource("b", "언논 2 :", "(=Aw)") == second)
                        click("fixture first source ends")
                        val endUntil = SystemClock.uptimeMillis() + 15_000
                        var firstEnded = false
                        while (SystemClock.uptimeMillis() < endUntil && !firstEnded) {
                            val current = uiAutomation.rootInActiveWindow
                            firstEnded = owned(current) && nodes(current).none {
                                it.isVisibleToUser && it.viewIdResourceName?.substringAfterLast('/') == "fixture_source_a"
                            }
                            if (!firstEnded) SystemClock.sleep(100)
                        }
                        check(firstEnded) { "Explicitly ended source row remains visible" }
                        val afterEnd = checkSource("b", "언논 2 :", "(=Aw)")
                        check(afterEnd.height() == second.height() && afterEnd.top == first.top)
                        check(checkSource("unknown", "언논 1 :", "(=BA)", "음향 수집 중", "인식 중", "미확정 음향").height() == unknown.height())
                        val afterEndRoot = uiAutomation.rootInActiveWindow
                        check(owned(afterEndRoot) && nodes(afterEndRoot).none {
                            it.isVisibleToUser && it.viewIdResourceName?.substringAfterLast('/') == "fixture_source_a"
                        })
                        click("fixture revoke sources")
                        val revokeUntil = SystemClock.uptimeMillis() + 15_000
                        while (SystemClock.uptimeMillis() < revokeUntil) {
                            val current = uiAutomation.rootInActiveWindow
                            if (owned(current) && nodes(current).none { it.isVisibleToUser &&
                                    it.viewIdResourceName?.substringAfterLast('/')?.startsWith("fixture_source_") == true }) {
                                // A recreated screen must stay on this page (PR run 53099682795 fell back to the first one).
                                val old = screens.lastActivity
                                click("fixture recreate screen")
                                val recreateUntil = SystemClock.uptimeMillis() + 15_000
                                while (screens.lastActivity === old && SystemClock.uptimeMillis() < recreateUntil)
                                    SystemClock.sleep(100)
                                check(screens.lastActivity !== old) { "The fixture screen was not recreated" }
                                click("fixture noise rows")
                                find("디지털 무음 1건 · 잡음 가능성 1건 (원문 유지) · 원문 펼치기")
                                find("synthetic weak whisper original")
                                find("합성 안내 ×3")
                                val noiseRoot = uiAutomation.rootInActiveWindow
                                check(owned(noiseRoot) && nodes(noiseRoot).none { it.isVisibleToUser &&
                                    it.text?.toString() == "synthetic digital silence original" })
                                click("디지털 무음 1건 · 잡음 가능성 1건 (원문 유지) · 원문 펼치기")
                                find("synthetic digital silence original")
                                find("synthetic weak whisper original")
                                return
                            }
                            SystemClock.sleep(100)
                        }
                        error("Revoked source rows remain visible")
                    }
                }
                SystemClock.sleep(100)
            }
            error("Synthetic progress row did not clear")
        } finally {
            removeMonitor(screens)
            runOnMainSync { (screens.lastActivity ?: fixture).finish() }
        }
    }

    private fun proveCompactRows() {
        val until = SystemClock.uptimeMillis() + 15_000
        val density = targetContext.resources.displayMetrics.density
        val fontScale = targetContext.resources.configuration.fontScale
        val expected = setOf("synthetic corrected.", "unconfirmed synthetic.")
        // Compose may merge the two Text descendants into one clickable node.
        // Match only the exact synthetic prefix and content, never substring
        // matches or a bare sentence that would miss the chat-label regression.
        fun content(row: AccessibilityNodeInfo): String? {
            val texts = nodes(row).filter { owned(it) && it.isVisibleToUser }
                .mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }.toList()
            return expected.singleOrNull { sentence ->
                val merged = Regex("^익명\\s*:\\s*,?\\s*${Regex.escape(sentence)}$")
                (texts.any(merged::matches) || ("익명 :" in texts && sentence in texts)) &&
                    texts.all { it == "익명 :" || it == sentence || merged.matches(it) }
            }
        }
        fun top(row: AccessibilityNodeInfo): Int = Rect().also(row::getBoundsInScreen).top
        while (SystemClock.uptimeMillis() < until) {
            val root = uiAutomation.rootInActiveWindow
            if (owned(root)) {
                val matches = nodes(root).filter { owned(it) && it.isVisibleToUser && it.isClickable && it.isEnabled }
                    .mapNotNull { row -> content(row)?.let { sentence -> Triple(top(row), sentence, row) } }.toList()
                val tagged = matches.filter { it.third.viewIdResourceName?.substringAfterLast('/') == "dictation_sentence_row" }
                // Prefer the actual Row tag when reported, otherwise select the
                // smallest matching clickable bounds, not an ancestor container.
                val rows = (if (tagged.size >= 3) tagged else matches)
                    .sortedBy { Rect().also(it.third::getBoundsInScreen).height() }
                    .distinctBy { it.first }.sortedBy { it.first }
                if (rows.size == 3) {
                    check(rows.map { it.second }.groupingBy { it }.eachCount() ==
                        mapOf("synthetic corrected." to 2, "unconfirmed synthetic." to 1)) {
                        "Chat rows did not preserve all exact synthetic contents"
                    }
                    val pitches = rows.zipWithNext { a,b -> (b.first-a.first)/(density*fontScale) }
                    check(pitches.all { it > 0f && it <= 24f }) {
                        "Synthetic memo row spacing exceeded compact limit: $pitches sp"
                    }
                    // The new clickable Row must still open the real edit UI.
                    // Only this owned synthetic transcript row is clicked; cancel
                    // without editing or confirming so later archive tests stay exact.
                    val editable = rows.first { it.second == "synthetic corrected." }.third
                    if (!editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        SystemClock.sleep(200)
                        continue
                    }
                    find("문장 고쳐 쓰기")
                    // Dialog can have a separate Compose semantics root without
                    // resource IDs. Match its actual editable node and exact text.
                    val fieldUntil = SystemClock.uptimeMillis() + 15_000
                    var fieldFound = false
                    while (SystemClock.uptimeMillis() < fieldUntil && !fieldFound) {
                        val active = uiAutomation.rootInActiveWindow
                        fieldFound = owned(active) && nodes(active).any {
                            owned(it) && it.isVisibleToUser && it.isEditable &&
                                it.text?.toString() == "synthetic corrected"
                        }
                        if (!fieldFound) SystemClock.sleep(100)
                    }
                    check(fieldFound) {
                        "Edit field must contain the exact original displayed sentence, without speaker prefix"
                    }
                    click("취소")
                    find("기기 내 Git 저장")
                    return
                }
            }
            SystemClock.sleep(200)
        }
        error("Three exact, labeled, clickable synthetic memo rows were not simultaneously visible")
    }

    private fun confirmSave() {
        click("기기 내 Git 저장")
        find("현재 속삭속기 기록 저장")
        click("저장")
    }

    private fun nodes(root: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (root != null) {
            yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
    }

    private val exactLabelFallback = mapOf(
        "consent_continue_button" to "확인했어요", // consent_ok_button in res/values/strings.xml
        "home_dictation_open" to "속삭속기 기록 보기", // dictation_home_open
    )
    private val safeDiagnosticText = setOf(
        "확인했어요", "속삭속기 기록 보기", "기기 내 Git 저장", "현재 속삭속기 기록 저장",
        "취소", "저장", "기기 내 Git 저장 완료", "이미 같은 내용이 저장돼 있어요",
        "기기 내 Git 저장 실패 또는 미지원",
    )

    private fun owned(node: AccessibilityNodeInfo?) =
        node?.packageName?.toString() == targetContext.packageName

    private fun find(label: String, timeout: Long = 15_000): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + timeout
        var diagnostic = "no active accessibility window"
        val fallback = exactLabelFallback[label]
        var nextScrollAt = SystemClock.uptimeMillis() + timeout / 2
        while (SystemClock.uptimeMillis() < deadline) {
            val root = uiAutomation.rootInActiveWindow
            val packageName = root?.packageName?.toString()
            if (owned(root)) {
                val visible = nodes(root).filter { owned(it) && it.isVisibleToUser }.toList()
                val ids = visible.mapNotNull { it.viewIdResourceName }.distinct().take(30)
                val safe = visible.mapNotNull { it.text?.toString() }.filter { it in safeDiagnosticText }.distinct()
                diagnostic = "package=$packageName visibleNodes=${visible.size} IDs=$ids knownUiText=$safe"
                visible.firstOrNull {
                    val text = it.text?.toString()
                    val description = it.contentDescription?.toString()
                    it.viewIdResourceName?.substringAfterLast('/') == label ||
                        text == label || description == label ||
                        (fallback != null && (text == fallback || description == fallback))
                }?.let { return it }
                // Move only the verified app's own scrollable view and only occasionally.
                // The fixed consent button is outside its scrolling content.
                val now = SystemClock.uptimeMillis()
                if (label != "consent_continue_button" && now >= nextScrollAt) {
                    visible.firstOrNull { it.isScrollable }
                        ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    nextScrollAt = now + 1000
                }
            } else {
                // Never interact with other apps, permission sheets, or system error dialogs.
                diagnostic = "activePackage=$packageName activeClass=${root?.className}"
            }
            SystemClock.sleep(200)
        }
        error("Missing expected UI control: $label; $diagnostic")
    }

    private fun click(label: String, timeout: Long = 15_000) {
        val deadline = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < deadline) {
            var node: AccessibilityNodeInfo? = find(label, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1))
            repeat(8) {
                val current = node ?: return@repeat
                if (!owned(current)) return@repeat
                if (current.isClickable && current.isEnabled &&
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                node = current.parent
            }
            // Compose may replace a semantics node between lookup and action. Re-find the
            // exact same owned control; never click by guessed coordinates.
            SystemClock.sleep(200)
        }
        error("Click failed for exact owned control $label")
    }

    private fun head(repo: File) =
        File(repo, "refs/heads/local").readText().trim().also { check(it.matches(Regex("[a-f0-9]{40}"))) }

    private fun textOid(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun body(repo: File, oid: String, type: String): ByteArray {
        check(oid.matches(Regex("[a-f0-9]{40}")))
        val bytes = InflaterInputStream(File(repo, "objects/${oid.take(2)}/${oid.drop(2)}").inputStream()).use { it.readBytes() }
        check(textOid(MessageDigest.getInstance("SHA-1").digest(bytes)) == oid)
        val split = bytes.indexOf(0)
        check(split > 0)
        val payload = bytes.copyOfRange(split + 1, bytes.size)
        check(String(bytes, 0, split, Charsets.UTF_8) == "$type ${payload.size}")
        return payload
    }

    private fun commitText(repo: File, oid: String) = body(repo, oid, "commit").toString(Charsets.UTF_8)

    private fun blobs(repo: File, commit: String): Map<String, String> {
        val tree = commitText(repo, commit).lineSequence().first { it.startsWith("tree ") }.substringAfter("tree ")
        val data = body(repo, tree, "tree")
        val result = linkedMapOf<String, String>()
        var p = 0
        while (p < data.size) {
            val start = p
            while (p < data.size && data[p] != 0.toByte()) p++
            check(p + 21 <= data.size)
            val name = String(data, start, p - start, Charsets.UTF_8).removePrefix("100644 ")
            val oid = textOid(data.copyOfRange(p + 1, p + 21))
            result[name] = body(repo, oid, "blob").toString(Charsets.UTF_8)
            p += 21
        }
        return result
    }

    private fun jsonl(text: String) = text.lineSequence().filter { it.isNotBlank() }.map(::JSONObject).toList()
}
