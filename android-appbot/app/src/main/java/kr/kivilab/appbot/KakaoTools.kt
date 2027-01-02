package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.PowerManager
import android.provider.MediaStore
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("kakao_rooms", "Read-only: the KakaoTalk chat list as the screen shows it (one entry per row with its texts); needs the chat list on screen",
            windowArgs().put("limit", int("Max rows, default 50"))),
        Triple("kakao_read", "Read-only: the messages of the chat open in KakaoTalk, top to bottom; pages (0-5) scrolls the chat back to gather older messages. restoreFocus true ends a main-screen fallback session after this successful read: the remembered app comes back to display 0 and the screen-awake lease ends (default false, so two reads in a row are not interrupted; kakao_restore_focus does the same later)",
            windowArgs().put("pages", int("Scroll-back pages to gather in that same window, default 0"))
                .put("restoreFocus", JSONObject().put("type", "boolean").put("description", "After this successful read, bring back the app remembered before the kakao_open fallback (default false)"))),
        Triple("kakao_files", "Read-only: files KakaoTalk saved that this app can see (granted Download folder, MediaStore under Android/media/com.kakao.talk); name, size, date",
            JSONObject().put("limit", int("Max files per source, default 100"))),
        Triple("kakao_open", "Open KakaoTalk on an off-screen virtual display so the phone screen is not touched; if Android refuses, the exact refusal and its cause are returned and nothing opens; only with fallback true is KakaoTalk then opened on the main screen, which takes the focus, the app that had the focus is remembered so it comes back after a successful kakao_read, and a bounded screen-awake lease (at most 300 s) keeps the idle screen from locking mid-session",
            JSONObject().put("fallback", JSONObject().put("type", "boolean").put("description", "Open on the main screen, taking the focus, when the off-screen launch is refused (default false)"))),
        Triple("kakao_restore_focus", "Bring back the app that was focused on the phone's main screen before a kakao_open fallback opened KakaoTalk there, and end its screen-awake lease: one verified attempt on display 0 (GLOBAL_ACTION_HOME when the home screen was in front), only while KakaoTalk is still the focused app, the screen is unlocked and the fallback is recent; kakao_read {restoreFocus:true} does the same after a read",
            JSONObject()),
    )
    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()

    /** Only these read; kakao_open opens (on fallback taking the focus) and kakao_restore_focus moves the focus back. */
    val READ_ONLY: Set<String> = setOf("kakao_rooms", "kakao_read", "kakao_files")

    // The virtual display and its surface live as long as the app does: closing them would end the tasks on it.
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    /** The app the owner had in front before a fallback opened KakaoTalk on the main screen, and when. */
    private data class PendingReturn(val packageName: String, val atMs: Long)
    private var pendingReturn: PendingReturn? = null

    /** Screen-awake lease for a main-screen session (see [KakaoSessionAwakePolicy]); null means nothing is held. */
    private var awakeLease: KakaoSessionAwakePolicy.Lease? = null
    private var wakeLock: PowerManager.WakeLock? = null
    /** Id and clock start of the latest main-screen session; each fallback open starts a new one. */
    private var awakeSession = 0L
    private var awakeSessionStart = 0L

    fun call(ctx: Context, name: String, a: JSONObject): String? = when (name) {
        "kakao_rooms" -> afterKakaoRead(ctx, withWindow(a) { rooms(it, a.optInt("limit", 50).coerceIn(1, 200)) }, restoreRequested = false)
        "kakao_read" -> afterKakaoRead(ctx, withWindow(a) { read(it, a.optInt("pages", 0).coerceIn(0, 5)) },
            restoreRequested = a.optBoolean("restoreFocus", false))
        "kakao_files" -> files(ctx, a.optInt("limit", 100).coerceIn(1, 500))
        "kakao_open" -> open(ctx, fallbackAsked(a))
        "kakao_restore_focus" -> restoreResult(ctx).let { it.put("ok", it.optBoolean("restored")).toString() }
        else -> null
    }

    @Synchronized
    private fun open(ctx: Context, fallback: Boolean): String {
        val launch = ctx.packageManager.getLaunchIntentForPackage(PKG)
            ?: return refusal("not_installed", "$PKG is not installed on this phone")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        // A new open replaces any earlier main-screen session: drop its remembered app and its screen-awake lease.
        pendingReturn = null
        releaseAwake()
        var refused: String
        var failure: KakaoFocusRestorePolicy.FailureInfo? = null
        var launching = false
        var launchAccepted = false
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
            launching = true
            ctx.startActivity(launch, opts.toBundle())
            launchAccepted = true
            launching = false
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
            val info = KakaoFocusRestorePolicy.classify(e.javaClass.simpleName, e.message ?: "", duringLaunch = launching)
            failure = info
            refused = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(1500)
            // Nothing was put on the display when the start was refused or never reached: free the display and its backing surface at once.
            if (!launchAccepted) releaseDisplay()
        }
        val previous = if (fallback) rememberedPrevious(ctx) else null
        return afterRefusal(refused, fallback, failure, previous) {
            ctx.startActivity(launch)
            pendingReturn = previous?.let { PendingReturn(it, System.currentTimeMillis()) }
            // The session now has KakaoTalk on the main screen: keep that screen awake, bounded (never an untimed lock).
            beginAwake(ctx, fresh = true)
        }
    }

    /** A refused or failed start left no task on the display. */
    private fun releaseDisplay() {
        runCatching { vdisplay?.release() }
        runCatching { reader?.close() }
        vdisplay = null
        reader = null
    }

    /** Windows the focus rules look at: the focused application window of each display (no root read for the rest). */
    private fun focusWindows(svc: AppBotA11yService): List<KakaoFocusRestorePolicy.Window> =
        WindowInventory.displays(svc).flatMap { (display, windows) ->
            windows.map { w ->
                val application = w.type == AccessibilityWindowInfo.TYPE_APPLICATION
                val focused = application && w.isFocused
                KakaoFocusRestorePolicy.Window(display, if (focused) w.root?.packageName?.toString() else null, application, focused)
            }
        }

    /** Package of the default home screen, or null when Android has none; home is brought back with GLOBAL_ACTION_HOME, not a launch intent. */
    private fun homePackage(ctx: Context): String? = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        ctx.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()

    /** A package this app can bring back to display 0: an app with a launch intent, or the home screen. */
    private fun bringBackable(ctx: Context, pkg: String): Boolean =
        pkg == homePackage(ctx) || ctx.packageManager.getLaunchIntentForPackage(pkg) != null

    private fun rememberedPrevious(ctx: Context): String? {
        val svc = AppBotA11yService.instance ?: return null
        return KakaoFocusRestorePolicy.snapshot(focusWindows(svc), ctx.packageName, PKG,
            sensitive = { WkadbPolicy.looksFinancial(it) },
            launchable = { bringBackable(ctx, it) })
    }

    private fun deviceLocked(ctx: Context): Boolean =
        runCatching { ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true }.getOrDefault(true)

    /**
     * Take ([fresh]) or extend the screen-awake lease for a main-screen session. A locked or sleeping
     * screen is never woken, and an extension is only granted while KakaoTalk still holds the phone
     * focus: otherwise nothing is held and the lease is dropped at once. The WakeLock carries the
     * lease's remaining time as its timeout, so even a missed release cannot outlive it.
     */
    @Suppress("DEPRECATION") // SCREEN_DIM_WAKE_LOCK has no public service-side replacement; the modern flag is a window flag and AppBot has no window in front here.
    @Synchronized
    private fun beginAwake(ctx: Context, fresh: Boolean) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return releaseAwake()
        if (!pm.isInteractive || deviceLocked(ctx)) return releaseAwake()
        if (!fresh) {
            val svc = AppBotA11yService.instance
            if (svc == null || KakaoFocusRestorePolicy.phoneFocus(focusWindows(svc)) != PKG) return releaseAwake()
        }
        val now = System.currentTimeMillis()
        val lease = if (fresh) {
            awakeSession += 1
            awakeSessionStart = now
            KakaoSessionAwakePolicy.start(awakeSession, awakeSessionStart, now)
        } else (awakeLease?.let { KakaoSessionAwakePolicy.renew(it, now) }
            // A lock released by a failed read may be taken again, but never past the same session's start + cap.
            ?: KakaoSessionAwakePolicy.start(awakeSession, awakeSessionStart, now))
        val remaining = KakaoSessionAwakePolicy.remainingMs(lease, now)
        if (lease == null || remaining <= 0L) return releaseAwake()
        awakeLease = lease
        val lock = wakeLock ?: runCatching {
            pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "appbot:kakao-session").also { it.setReferenceCounted(false) }
        }.getOrNull()?.also { wakeLock = it } ?: return
        runCatching {
            if (lock.isHeld) lock.release()
            lock.acquire(remaining)
        }.onFailure { releaseAwake(lease.id) }
    }

    /**
     * Drop the lease and the WakeLock at once; safe to call when nothing is held. With [ownerSession]
     * only that session's lease is touched: an older session can never release a newer session's lock.
     */
    @Synchronized
    private fun releaseAwake(ownerSession: Long? = null) {
        val lease = awakeLease
        if (ownerSession != null && lease != null && !KakaoSessionAwakePolicy.ownedBy(lease, ownerSession)) return
        awakeLease = null
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    /**
     * After a KakaoTalk read: renew the bounded awake lease while the session goes on, or end it
     * when the caller asked for the restore ([restoreRequested], `kakao_read {restoreFocus:true}`).
     * A failed read releases the lock at once. The read's own fields are unchanged; a restore goes
     * under `focusRestore`.
     */
    @Synchronized
    private fun afterKakaoRead(ctx: Context, result: String, restoreRequested: Boolean): String {
        if (awakeLease == null && pendingReturn == null) return result
        val out = runCatching { JSONObject(result) }.getOrNull() ?: return result
        if (!out.optBoolean("ok")) {
            releaseAwake()
            return result
        }
        if (pendingReturn == null) {
            releaseAwake() // nothing to give the focus back to: the session is over after this read
            return result
        }
        if (KakaoFocusRestorePolicy.shouldRestoreAfterRead(restoreRequested, hasPrevious = true))
            return out.put("focusRestore", restoreResult(ctx)).toString()
        beginAwake(ctx, fresh = false) // the session keeps reading: extend the lease (never past the session cap)
        return out.toString()
    }

    /** One attempt to put the remembered app back on display 0, under [KakaoFocusRestorePolicy.verdict]. */
    @Synchronized
    private fun restoreResult(ctx: Context): JSONObject {
        val ownerSession = awakeLease?.id
        try {
            val pending = pendingReturn
                ?: return JSONObject().put("restored", false).put("reason", KakaoFocusRestorePolicy.Verdict.NO_PREVIOUS_FOCUS.wire)
            val svc = AppBotA11yService.instance
                ?: return JSONObject().put("restored", false).put("reason", "accessibility_unavailable")
            val verdict = KakaoFocusRestorePolicy.verdict(pending.packageName, PKG, focusWindows(svc), deviceLocked(ctx),
                System.currentTimeMillis() - pending.atMs,
                launchable = { bringBackable(ctx, it) })
            pendingReturn = null // one attempt per fallback, whatever it answers
            if (verdict != KakaoFocusRestorePolicy.Verdict.RESTORE)
                return JSONObject().put("restored", false).put("reason", verdict.wire).put("previousPackage", pending.packageName)
            if (pending.packageName == homePackage(ctx)) {
                // The home screen is not an app to launch: the a11y global action brings the launcher back.
                if (!svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                    return JSONObject().put("restored", false).put("reason", "launch_rejected").put("previousPackage", pending.packageName)
            } else {
                val back = ctx.packageManager.getLaunchIntentForPackage(pending.packageName)
                    ?: return JSONObject().put("restored", false).put("reason", KakaoFocusRestorePolicy.Verdict.NOT_LAUNCHABLE.wire).put("previousPackage", pending.packageName)
                // NEW_TASK only (no SINGLE_TOP / REORDER_TO_FRONT): the app's own task comes back as it was, without recreating its root.
                back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    svc.startActivity(back, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
                } catch (_: Exception) {
                    return JSONObject().put("restored", false).put("reason", "launch_rejected").put("previousPackage", pending.packageName)
                }
            }
            val verified = awaitVerifiedForeground(
                poll = { if (KakaoFocusRestorePolicy.phoneFocus(focusWindows(svc)) == pending.packageName) ForegroundWindow(Display.DEFAULT_DISPLAY, -1) else null },
                pause = { Thread.sleep(150) })
            return if (verified != null)
                JSONObject().put("restored", true).put("verified", true).put("package", pending.packageName).put("displayId", Display.DEFAULT_DISPLAY)
            else JSONObject().put("restored", false).put("reason", "not_verified").put("requested", true).put("previousPackage", pending.packageName)
        } finally {
            releaseAwake(ownerSession) // finished, cancelled or failed: only this session's screen-awake lease ends
        }
    }

    /** The main screen is the owner's: nothing opens there unless the caller asks for it. */
    internal fun fallbackAsked(a: JSONObject): Boolean = a.optBoolean("fallback", false)

    internal fun afterRefusal(
        refused: String,
        fallback: Boolean,
        failure: KakaoFocusRestorePolicy.FailureInfo? = null,
        previousFocus: String? = null,
        openOnMain: () -> Unit,
    ): String {
        val out = JSONObject().put("ok", false).put("error", "offscreen_refused").put("refusal", refused)
        failure?.let { f ->
            out.put("reason", f.failure.wire).put("exception", f.exception)
            KakaoFocusRestorePolicy.explanation(f.failure)?.let { out.put("explanation", it) }
        }
        if (!fallback) return out.put("fallback", "not requested").toString()
        return try {
            openOnMain()
            out.put("fallback", "opened on the main screen")
            if (previousFocus != null) out.put("previousFocus", previousFocus)
                .put("restore", "kakao_restore_focus when done, or kakao_read {restoreFocus:true} on the last read (display 0, one attempt, within ${KakaoFocusRestorePolicy.AUTO_RESTORE_MAX_AGE_MS / 1000} s); the screen-awake lease lasts at most ${KakaoSessionAwakePolicy.MAX_SESSION_MS / 1000} s and is released on restore, on a failed read or on a new kakao_open")
            else out.put("previousFocus", JSONObject.NULL)
                .put("restore", "none: the phone screen had no single launchable focused app to save")
            out.toString()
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
