package kr.kivilab.appbot

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only KakaoTalk tools (owner order 2026-12-09): what the Accessibility service can see of
 * com.kakao.talk plus the files the app saved where Android lets this app look. Nothing here sends,
 * deletes or taps: kakao_read may scroll the open chat backwards to collect earlier messages, nothing else.
 *
 * Limits, stated in every refusal instead of guessed around: another app's window is readable only
 * while Android exposes it (a window on a display the service cannot see answers no_window); the
 * folder Android/media/com.kakao.talk is outside every Storage Access Framework tree on Android 11+, so
 * kakao_files reaches it only through MediaStore (images, video, audio) and the granted Download folder.
 */
object KakaoTools {
    const val PKG = "com.kakao.talk"
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)

    private fun windowArgs() = JSONObject()
        .put("displayId", int("Exact Android display ID; required with windowId for a pinned read"))
        .put("windowId", int("Exact Android accessibility window ID; required with displayId for a pinned read"))
        .put("packageName", JSONObject().put("type", "string").put("description", "Optional explicit package; must be com.kakao.talk"))

    private val BACKFILL = "kakao_archive_backfill"
    private val ARCHIVE_STATUS = "notification_archive_status"
    internal val ARCHIVE_WRITES = setOf(BACKFILL, ARCHIVE_STATUS)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple(BACKFILL, "Save the visible KakaoTalk window to the device-only archive. Needs exact displayId and windowId. Does not open, scroll, mark read, or return the captured text.",
            windowArgs()),
        Triple(ARCHIVE_STATUS, "Retry pending local notification Git writes and report archive counts and capture status. Does not return any content.",
            JSONObject()),
        Triple("kakao_rooms", "Read-only: the KakaoTalk chat list as the screen shows it (one entry per row with its texts); needs the chat list on screen",
            windowArgs().put("limit", int("Max rows, default 50"))),
        Triple("kakao_read", "Read-only: the messages of the chat open in KakaoTalk, top to bottom; pages (0-5) scrolls the chat back to gather older messages",
            windowArgs().put("pages", int("Scroll-back pages to gather in that same window, default 0"))),
        Triple("kakao_files", "Read-only: files KakaoTalk saved that this app can see (granted Download folder, MediaStore under Android/media/com.kakao.talk); name, size, date",
            JSONObject().put("limit", int("Max files per source, default 100"))),
        Triple("kakao_open", "Open KakaoTalk on an off-screen virtual display so the phone screen is not touched; if Android refuses, the exact refusal is returned and, with fallback true (default), KakaoTalk is opened normally",
            JSONObject().put("fallback", JSONObject().put("type", "boolean").put("description", "Open on the main screen when the off-screen launch is refused (default true)"))),
    )
    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()

    // The virtual display and its surface live as long as the app does: closing them would end the tasks on it.
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    fun call(ctx: Context, name: String, a: JSONObject): String? = when (name) {
        BACKFILL -> if (!a.has("displayId") || !a.has("windowId")) {
            refusal("window_required", "select an exposed KakaoTalk window via a11y_windows; no fallback window is used")
        } else withWindow(a) { backfill(ctx, it) }
        ARCHIVE_STATUS -> archiveResult {
            LocalNotificationArchive.status(ctx)
                .put("notificationAccessGranted", AndroidNotificationCapture.accessGranted(ctx))
                .put("notificationListenerConnected", AndroidNotificationCapture.connected)
                .put("notificationWriteError", AndroidNotificationCapture.storageError)
                .put("kakaoAutoBackfillEnabled", KakaoPassiveArchive.enabled(ctx))
        }
        "kakao_rooms" -> withWindow(a) { rooms(it, a.optInt("limit", 50).coerceIn(1, 200)) }
        "kakao_read" -> withWindow(a) { read(it, a.optInt("pages", 0).coerceIn(0, 5)) }
        "kakao_files" -> files(ctx, a.optInt("limit", 100).coerceIn(1, 500))
        "kakao_open" -> open(ctx, a.optBoolean("fallback", true))
        else -> null
    }

    @Synchronized
    private fun open(ctx: Context, fallback: Boolean): String {
        val launch = ctx.packageManager.getLaunchIntentForPackage(PKG)
            ?: return refusal("not_installed", "$PKG is not installed on this phone")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        var refused: String
        try {
            if (vdisplay == null) {
                val ir = ImageReader.newInstance(1080, 2400, PixelFormat.RGBA_8888, 2)
                val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                vdisplay = dm.createVirtualDisplay("appbot-offscreen", 1080, 2400, 420, ir.surface, flags)
                reader = ir
            }
            val id = vdisplay?.display?.displayId ?: throw IllegalStateException("virtual display has no id")
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(id)
            ctx.startActivity(launch, opts.toBundle())
            var selected: KakaoWindow<AccessibilityNodeInfo>? = null
            var last = emptyList<KakaoWindow<AccessibilityNodeInfo>>()
            awaitKakaoDisplay(id, 12, { Thread.sleep(500) }) {
                last = AppBotA11yService.instance?.kakaoWindows().orEmpty()
                selected = last.singleOrNull { it.key.displayId == id }
                // Presence alone is not sufficient if Android exposes two candidate roots.
                last.map { it.key.displayId }.filter { it != id || selected != null }.toSet()
            }
            selected?.let {
                return JSONObject().put("ok", true).put("offscreen", true).putWindow(it.key).toString()
            }
            val seen = last.map { it.key.displayId }.distinct().sorted()
            refused = when {
                id in seen -> "launch accepted for display $id but multiple $PKG windows are exposed there; choose an exact window from a11y_windows"
                seen.isEmpty() -> "launch accepted for display $id but the Accessibility service sees no $PKG window on any display"
                else -> "launch accepted for display $id but $PKG is only exposed on displays $seen"
            }
        } catch (e: Exception) {
            refused = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(1500)
        }
        val out = JSONObject().put("ok", false).put("error", "offscreen_refused").put("refusal", refused)
        if (!fallback) return out.put("fallback", "not requested").toString()
        return try {
            ctx.startActivity(launch)
            out.put("fallback", "opened on the main screen").toString()
        } catch (e: Exception) {
            out.put("fallback", "main-screen launch failed: " + (e.javaClass.simpleName + ": " + (e.message ?: "")).take(200)).toString()
        }
    }

    private fun refusal(error: String, detail: String) =
        JSONObject().put("ok", false).put("error", error).put("detail", detail).toString()

    private fun JSONObject.putWindow(key: KakaoWindowKey): JSONObject =
        put("packageName", PKG).put("displayId", key.displayId).put("windowId", key.windowId)

    private fun exactWindow(key: KakaoWindowKey): KakaoWindow<AccessibilityNodeInfo>? =
        selectKakaoWindow(AppBotA11yService.instance?.kakaoWindows().orEmpty(), key) { null }

    private fun withWindow(a: JSONObject, block: (KakaoWindow<AccessibilityNodeInfo>) -> String): String {
        val pinned = a.has("displayId") || a.has("windowId") || a.has("packageName")
        val key = if (pinned) {
            val display = a.opt("displayId") as? Int
            val window = a.opt("windowId") as? Int
            if ((a.has("packageName") && a.opt("packageName") != PKG) ||
                display == null || display < 0 || window == null || window < 0) {
                return refusal("invalid_window", "supply non-negative displayId and windowId from a11y_windows or kakao_open; packageName must be $PKG")
            }
            KakaoWindowKey(display, window)
        } else null
        val svc = AppBotA11yService.instance
            ?: return refusal("a11y_off", "Accessibility service is not enabled")
        val candidates = svc.kakaoWindows()
        val selected = selectKakaoWindow(candidates, key) {
            svc.rootInActiveWindow?.takeIf { it.packageName?.toString() == PKG }?.windowId
        } ?: return when {
            key != null -> refusal("window_not_available", "the exact $PKG window on display ${key.displayId} (window ${key.windowId}) is not exposed")
            candidates.size > 1 -> refusal("ambiguous_window", "multiple KakaoTalk windows are exposed; choose displayId and windowId from a11y_windows")
            else -> refusal("no_window", "KakaoTalk has no window this service can read")
        }
        return block(selected)
    }

    private fun windowChanged() = refusal("window_changed", "the selected KakaoTalk window changed during the read; no other window was used")

    private fun belongsTo(windowId: Int, node: AccessibilityNodeInfo) =
        node.windowId == windowId && node.packageName?.toString() == PKG && node.isVisibleToUser

    private fun texts(windowId: Int, n: AccessibilityNodeInfo, out: MutableList<Triple<String, String, Int>>, budget: IntArray) {
        if (budget[0]-- <= 0 || !belongsTo(windowId, n)) return
        val t = n.text?.toString().orEmpty().ifBlank { n.contentDescription?.toString().orEmpty() }
        if (t.isNotBlank()) {
            val r = android.graphics.Rect(); n.getBoundsInScreen(r)
            out.add(Triple(t, n.viewIdResourceName.orEmpty(), r.top))
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { texts(windowId, it, out, budget) }
    }

    private fun firstScrollable(windowId: Int, n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!belongsTo(windowId, n)) return null
        if (n.isScrollable) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> firstScrollable(windowId, c)?.let { return it } }
        return null
    }

    private fun rooms(window: KakaoWindow<AccessibilityNodeInfo>, limit: Int): String {
        val id = window.key.windowId
        val list = firstScrollable(id, window.root) ?: return refusal("no_list", "no scrollable chat list on the KakaoTalk screen; open the chat list tab")
        val rows = JSONArray()
        for (i in 0 until list.childCount) {
            if (rows.length() >= limit) break
            val row = list.getChild(i) ?: continue
            val parts = ArrayList<Triple<String, String, Int>>(); texts(id, row, parts, intArrayOf(40))
            if (parts.isEmpty()) continue
            rows.put(JSONObject().put("title", parts[0].first).put("texts", JSONArray(parts.map { it.first }))
                .put("ids", JSONArray(parts.map { it.second })))
        }
        if (window.resolveAgain(::exactWindow) == null) return windowChanged()
        return JSONObject().put("ok", true).putWindow(window.key).put("rooms", rows).put("count", rows.length())
            .put("note", "title is the first text of each row; the other texts keep screen order (last message, time, unread badge)").toString()
    }

    private fun read(window: KakaoWindow<AccessibilityNodeInfo>, pages: Int): String {
        val id = window.key.windowId
        val seen = LinkedHashSet<String>()
        val messages = ArrayList<JSONObject>()
        fun collect(r: AccessibilityNodeInfo, front: Boolean) {
            val parts = ArrayList<Triple<String, String, Int>>(); texts(id, r, parts, intArrayOf(600))
            val fresh = parts.sortedBy { it.third }.filter { seen.add(it.first + "|" + it.third) }
            val objs = fresh.map { JSONObject().put("text", it.first).put("id", it.second) }
            if (front) messages.addAll(0, objs) else messages.addAll(objs)
        }
        collect(window.root, false)
        var scrolled = 0
        for (page in 0 until pages) {
            val before = window.resolveAgain(::exactWindow) ?: return windowChanged()
            val list = firstScrollable(id, before.root) ?: break
            if (!list.refresh() || !belongsTo(id, list) ||
                window.resolveAgain(::exactWindow) == null) return windowChanged()
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) break
            scrolled++
            Thread.sleep(400)
            val again = window.resolveAgain(::exactWindow) ?: return windowChanged()
            collect(again.root, true)
        }
        if (window.resolveAgain(::exactWindow) == null) return windowChanged()
        return JSONObject().put("ok", true).putWindow(window.key).put("messages", JSONArray(messages)).put("count", messages.size)
            .put("scrolledBack", scrolled).toString()
    }

    private fun archiveResult(block: () -> JSONObject): String =
        runCatching { block().toString() }.getOrElse {
            refusal("archive_storage_failed", "Could not write to the device-local archive. No text was returned.")
        }

    private fun backfill(ctx: Context, window: KakaoWindow<AccessibilityNodeInfo>): String {
        val id = window.key.windowId
        fun snapshot(node: AccessibilityNodeInfo): JSONArray {
            val entries = JSONArray()
            val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
            pending.add(node)
            while (pending.isNotEmpty()) {
                val current = pending.removeLast()
                if (!belongsTo(id, current) || current.isEditable || current.isPassword) continue
                val text = current.text?.toString()
                val description = current.contentDescription?.toString()
                if (!text.isNullOrBlank() || !description.isNullOrBlank()) {
                    entries.put(JSONObject()
                        .put("text", text ?: JSONObject.NULL)
                        .put("description", description ?: JSONObject.NULL)
                        .put("resourceId", current.viewIdResourceName ?: JSONObject.NULL))
                }
                for (i in current.childCount - 1 downTo 0) current.getChild(i)?.let(pending::add)
            }
            return entries
        }
        val contents = snapshot(window.root)
        val again = window.resolveAgain(::exactWindow) ?: return windowChanged()
        // Android may reuse an accessibility window/root ID while the visible conversation changes.
        // Check the actual ordered viewport twice; never silently archive a replacement viewport.
        if (snapshot(again.root).toString() != contents.toString()) return windowChanged()
        if (contents.length() == 0) return refusal("no_visible_text", "No text exposed in the selected KakaoTalk viewport.")
        val record = JSONObject().putWindow(window.key).put("coverage", "visible_window_only").put("nodes", contents)
        return archiveResult {
            LocalNotificationArchive.append(ctx, LocalNotificationArchive.ACCESSIBILITY, record)
                .put("coverage", "visible_window_only").put("visibleNodeCount", contents.length())
        }
    }

    private fun files(ctx: Context, limit: Int): String {
        val out = JSONObject().put("ok", true)
        val saf = JSONObject()
        for ((label, path) in listOf("download" to "KakaoTalk", "download" to "KakaoTalkDownload", "download" to "Download/KakaoTalk", "documents" to "KakaoTalk")) {
            val r = runCatching { JSONObject(SafStore.list(ctx, label, path)) }.getOrNull() ?: continue
            if (r.optBoolean("ok")) saf.put("$label:$path", r.optJSONArray("entries") ?: JSONArray())
            else saf.put("$label:$path", JSONObject().put("refused", r.optString("error", r.optBoolean("needsGrant").toString())))
        }
        out.put("safFolders", saf)
        val media = JSONArray()
        var mediaError: String? = null
        try {
            val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.RELATIVE_PATH)
            ctx.contentResolver.query(MediaStore.Files.getContentUri("external"), cols,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("Android/media/$PKG/%"),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                while (c.moveToNext() && media.length() < limit)
                    media.put(JSONObject().put("name", c.getString(0)).put("size", c.getLong(1)).put("modified", c.getLong(2) * 1000)
                        .put("mime", c.getString(3) ?: "").put("path", c.getString(4) ?: ""))
            }
        } catch (e: Exception) { mediaError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(120) }
        out.put("mediaStore", media)
        if (mediaError != null) out.put("mediaStoreError", mediaError)
        out.put("limits", "Android 11+ hides Android/media/$PKG from every folder grant; MediaStore shows only images, video and audio there (media permission needed); other file types are reachable only after KakaoTalk saves them to Download")
        return out.toString()
    }
}
