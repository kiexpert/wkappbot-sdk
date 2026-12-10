package kr.kivilab.appbot

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

/** Real platform DocumentsUI clicks; only these synthetic CI fixtures are read or written. */
internal class SkillSafPickerProof(private val inst: Instrumentation) {
    private val ctx = inst.targetContext
    private val history = SkillRecoveryStore(ctx)
    private lateinit var lab: DebugSkillRecoveryActivity

    fun backup() {
        launchLab()
        check(history.load(ID) == null)
        appClick("Load local history")
        waitStatus("No local edit yet")
        edit("saf no backup yet")
        appClick("Commit local edit")
        waitStatus("Local revision")
        check(snapshotNames().isEmpty())

        appClick("Choose Documents folder and enable auto-backup")
        pickerClick(FOLDER)
        pickerClick("Use this folder")
        pickerClick("Allow")
        waitStatus("No snapshot has been written yet")
        check(snapshotNames().isEmpty()) { "Choosing a folder must not write" }

        // Recreate the Activity to prove foreground state is not carrying the grant.
        inst.runOnMainSync { lab.finish() }
        inst.waitForIdleSync()
        launchLab()
        waitStatus("Auto-backup on")
        appClick("Load local history")
        waitStatus("Local revision")
        edit("saf first checkpoint")
        appClick("Commit local edit")
        waitStatus("Automatic backup created and verified")
        val first = snapshotNames()
        check(first.size == 1) { "Expected one verified snapshot; found ${first.size}" }
        val firstHead = history.load(ID)?.head

        // Identical commit remains the same head and cannot create another document.
        appClick("Commit local edit")
        waitStatus("Local revision", without = "Automatic backup created")
        check(history.load(ID)?.head == firstHead && snapshotNames() == first)

        edit("saf second checkpoint")
        appClick("Commit local edit")
        waitStatus("Automatic backup created and verified")
        val both = snapshotNames()
        check(both.size == 2 && both.containsAll(first)) { "Old verified bytes were not preserved" }

        val tree = checkNotNull(grant())
        ctx.contentResolver.releasePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        check(grant() == null)
        edit("saf committed after OS revoke")
        appClick("Commit local edit")
        waitStatus("no backup: folder access was removed")
        check(history.load(ID)?.edit?.fields == fields("saf committed after OS revoke"))
        check(snapshotNames() == both) { "Write after Android revoked the grant" }
        appClick("Turn off auto-backup")
        waitStatus("Existing snapshots were kept")
        edit("saf committed after opt out")
        appClick("Commit local edit")
        waitStatus("Local revision", without = "Automatic backup created")
        check(snapshotNames() == both) { "Write after owner switched auto-backup off" }
    }

    fun restore(file: String) {
        launchLab()
        check(history.load(ID) == null && grant() == null)
        waitStatus("Auto-backup off")
        appClick("Load local history")
        waitStatus("No local edit yet")
        appClick("Choose backup file and preview restore")
        pickerClick(FOLDER)
        check(file.matches(Regex("WKAppBot-skill-[A-Za-z0-9-]+[.]json")))
        pickerClick(file, documentTouch = true)
        waitStatus("Preview only. Apply to commit.")
        check(history.load(ID) == null) { "Preview wrote a revision" }
        appClick("Apply conflict-free preview")
        waitStatus("Restored local revision")
        check(history.load(ID)?.edit?.fields == fields("saf first checkpoint"))
    }

    private fun launchLab() {
        lab = inst.startActivitySync(Intent(ctx, DebugSkillRecoveryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DebugSkillRecoveryActivity
    }

    private fun grant() = ctx.contentResolver.persistedUriPermissions.singleOrNull {
        it.isReadPermission && it.isWritePermission &&
            DocumentsContract.isTreeUri(it.uri) &&
            DocumentsContract.getTreeDocumentId(it.uri) == "primary:Documents/$FOLDER"
    }?.uri

    private fun snapshotNames(): Set<String> {
        // Android 14 UiAutomation launches Runtime.exec directly: shell pipes and globbing do not run.
        val folder = "/sdcard/Documents/$FOLDER"
        check(shellLines("ls -ld $folder").singleOrNull()?.endsWith(folder) == true) { "Synthetic Documents folder inaccessible" }
        val filenames = shellLines("ls -1 $folder")
            .filter { it.startsWith("WKAppBot-skill-") && it.endsWith(".json") }
        return filenames.map { name ->
            check(name.matches(Regex("WKAppBot-skill-[A-Za-z0-9-]+[.]json"))) { "Unexpected snapshot filename" }
            val hash = shellLines("sha256sum $folder/$name").singleOrNull()
            check(hash != null && hash.matches(Regex("[a-f0-9]{64} +${Regex.escape("$folder/$name")}"))) {
                "Cannot hash synthetic snapshot $name"
            }
            hash
        }.toSet()
    }

    private fun shellLines(command: String): List<String> =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readLines() }

    private fun edit(value: String) {
        inst.runOnMainSync {
            val field = descendants(lab.window.decorView).filterIsInstance<EditText>()
                .single { it.contentDescription == "Local skill JSON" }
            field.setText("""{"title":"$value"}""")
        }
    }
    private fun fields(value: String) = SkillRecoveryStore.parseFields("""{"title":"$value"}""")

    private fun appClick(label: String) {
        check(waitUntil {
            var clicked = false
            inst.runOnMainSync {
                val button = descendants(lab.window.decorView).filterIsInstance<Button>()
                    .singleOrNull { it.text.toString() == label }
                if (button?.isEnabled == true) clicked = button.performClick()
            }
            clicked
        }) { "Lab control unavailable: $label" }
    }

    private fun waitStatus(needle: String, without: String? = null) {
        var observed = ""
        check(waitUntil {
            var ready = false
            inst.runOnMainSync {
                val views = descendants(lab.window.decorView)
                observed = views.filterIsInstance<TextView>().filterNot { it is Button || it is EditText }
                    .joinToString(" | ") { it.text.toString() }
                ready = views.filterIsInstance<Button>().all { it.isEnabled }
            }
            ready && observed.contains(needle) && (without == null || !observed.contains(without))
        }) { "Expected lab status $needle; saw $observed" }
    }

    private fun pickerClick(label: String, documentTouch: Boolean = false) {
        var observed = "no active window"
        check(waitUntil {
            val root = inst.uiAutomation.rootInActiveWindow ?: return@waitUntil false
            val packageName = root.packageName?.toString().orEmpty()
            observed = "active package=$packageName"
            if (!packageName.endsWith(".documentsui")) return@waitUntil false
            val candidates = root.findAccessibilityNodeInfosByText(label).filter { node ->
                (node.text?.toString()?.equals(label, ignoreCase = !documentTouch) == true ||
                    node.contentDescription?.toString()?.equals(label, ignoreCase = !documentTouch) == true) &&
                    node.isVisibleToUser
            }
            observed += "; exact visible=${candidates.size}; enabled=${candidates.count { it.isEnabled }}"
            if (documentTouch) {
                // DocumentsUI directory cards open through its RecyclerView gesture listener.
                // Touch only the exact unique visible and enabled file title; never guess a tile.
                val node = candidates.singleOrNull()?.takeIf { it.isEnabled } ?: return@waitUntil false
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (bounds.isEmpty) return@waitUntil false
                return@waitUntil touchCenter(bounds)
            }
            candidates.filter { it.isEnabled }.any { node ->
                generateSequence<AccessibilityNodeInfo>(node) { it.parent }.take(5).any {
                    it.isEnabled && it.isClickable && it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }) { "DocumentsUI control unavailable: $label ($observed; ${pickerSummary()})" }
    }

    private fun touchCenter(bounds: Rect): Boolean {
        val time = SystemClock.uptimeMillis()
        fun send(action: Int): Boolean {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { inst.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
        }
        return send(MotionEvent.ACTION_DOWN) && send(MotionEvent.ACTION_UP)
    }

    private fun pickerSummary(): String {
        val root = inst.uiAutomation.rootInActiveWindow ?: return "no accessibility root"
        if (!root.packageName.toString().endsWith(".documentsui")) return "not DocumentsUI"
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        val labels = mutableListOf<String>()
        repeat(80) {
            val node = queue.pollFirst() ?: return labels.take(22).joinToString(" | ")
            if (node.isVisibleToUser) {
                val label = (node.text ?: node.contentDescription)?.toString()?.take(120)
                if (!label.isNullOrBlank()) labels += "$label (enabled=${node.isEnabled})"
                for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
            }
        }
        return labels.take(22).joinToString(" | ")
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun waitUntil(check: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        do {
            if (check()) return true
            SystemClock.sleep(300)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private companion object {
        const val FOLDER = "WKAppBot-Recovery-Fixture"
        const val ID = "fixture/local-skill"
    }
}
