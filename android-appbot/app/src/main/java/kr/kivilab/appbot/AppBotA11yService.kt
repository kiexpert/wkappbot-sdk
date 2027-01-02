package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.util.Log
import android.os.Looper
import android.os.Handler
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

internal const val NO_ACTIVE_A11Y_WINDOW = "No active accessibility window. Open the target app on the device and try again."

/**
 * Exposes the foreground window as a JSON tree and performs actions on it.
 * Every action is focusless: it works on AccessibilityNodeInfo, never on coordinates first.
 */
class AppBotA11yService : AccessibilityService() {

    companion object {
        /** Labelled nodes gathered per skip attempt: enough for a button, its label and a stray match. */
        private const val MAX_SKIP_HITS = 8

        @Volatile
        var instance: AppBotA11yService? = null
            private set
    }

    private val youtubeRotation by lazy { YoutubeRotationRecovery(this) }
    private val secondarySkip by lazy { YoutubeSecondarySkipPoller(this) }
    private val skipPressGuard = YoutubeSkipTarget.PressGuard()
    private val skipHandler by lazy { Handler(Looper.getMainLooper()) }
    private val skipRescan by lazy {
        YoutubeSkipRescan(
            postDelayed = { task, delayMs -> skipHandler.postDelayed(task, delayMs) },
            remove = { task -> skipHandler.removeCallbacks(task) },
            log = { line -> Log.i("AppBotSkipAd", line) }
        )
    }

    internal fun updateYoutubeRotationRecovery() {
        youtubeRotation.configure()
        secondarySkip.refresh()
        if (!YoutubeSkipAd.isEnabled(this)) {
            skipRescan.cancel()
            cancelFocusRestore()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Accessibility InputMethod runs alongside the user's selected keyboard.
            runCatching {
                val info = serviceInfo
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                serviceInfo = info
            }
        }
        AppReplacedReceiver.finishRelaunchFromA11y(applicationContext)
        instance = this
        secondarySkip.start()
        updateYoutubeRotationRecovery()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        A11yLlmTools.noteEvent()
        youtubeRotation.onEvent(event)
        // Tree is read on demand by the MCP server; no event caching here.
        // Skip-ad is the one thing driven by the event stream itself, not polled on demand: the
        // button must be pressed the moment it appears, not whenever an AI next happens to call
        // a11y_tree.
        event ?: return
        // Metadata-only screen watch: a focus or keyboard (IME) change refreshes the precheck snapshot off the main
        // thread (package, window id, display id, IME visibility/package/bounds; never text, suggestions or passwords).
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            ScreenMetaWatch.onWindowEvent()
        }
        val packageName = event.packageName?.toString() ?: return
        if (YoutubeSkipAd.targetPackageMatches(this, packageName)) {
            onSkipAdEvent(packageName, event.windowId)
        }
        // Bell nudge: an app came to the front, and a followed conversation in it may still have unacknowledged notices.
        // Opt-in and debounced inside; a cheap preference read when the owner has not turned it on.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) AiBellNudge.onForeground(this, packageName)
    }

    private fun onSkipAdEvent(packageName: String, windowId: Int) {
        val result = YoutubeSkipAd.maybeSkip(this, this, packageName, windowId)
        fun window() = allWindows().firstOrNull { it.id == windowId }
        // An overlay or keyboard event must not replace the re-scan of the app window.
        if (result is YoutubeSkipRescan.Result.NoPress) {
            if (windowId < 0) return
            val type = window()?.type
            if (type != null && type != AccessibilityWindowInfo.TYPE_APPLICATION) return
        }
        skipRescan.afterEvent(
            result,
            listed = { window() != null || rootInActiveWindow?.windowId == windowId },
            attempt = { YoutubeSkipAd.maybeSkip(this, this, packageName, windowId) }
        )
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        skipRescan.cancel()
        cancelFocusRestore()
        secondarySkip.stop()
        youtubeRotation.stop()
        ScreenMetaWatch.cancel()
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        skipRescan.cancel()
        cancelFocusRestore()
        secondarySkip.stop()
        youtubeRotation.stop()
        ScreenMetaWatch.cancel()
        instance = null
        return super.onUnbind(intent)
    }

    /** Open a fixed OpenAI plugin registration page without depending on launcher icons.
     *  Android still controls lock-screen and user consent; this never unlocks a device.
     */
    fun openPortal(url: String): Boolean {
        if (url != "https://chatgpt.com/plugins" &&
            url != "https://platform.openai.com/apps" &&
            url != "https://platform.openai.com/plugins") return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Browser content can be deeper than twelve accessibility levels.
     * Enforce both depth and total-node budgets to avoid unbounded Binder
     * traversal. Results remain behind the owner's authorized MCP token.
     */
    /** Root of the first window of [pkg] this service can read: the active window when it matches, else any window on any display. */
    fun rootOfPackage(pkg: String): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }?.let { return it }
        for (w in allWindows()) {
            val r = w.root ?: continue
            if (r.packageName?.toString() == pkg) return r
        }
        return null
    }

    /**
     * The window the no-target verbs act on: the active window, else the topmost readable application window of any
     * display (on DeX the focus can sit on a window this service cannot call active, or on another display), so a
     * verb without a target still reaches something instead of failing with "no active window".
     */
    fun activeOrTopRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { return it }
        return allWindows().filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }.firstNotNullOfOrNull { it.root }
    }

    /** Windows of one display (API 30+); on older Android only display 0 exists. */
    fun windowsOfDisplay(displayId: Int): List<android.view.accessibility.AccessibilityWindowInfo> =
        if (android.os.Build.VERSION.SDK_INT >= 30) windowsOnAllDisplays.get(displayId)?.toList().orEmpty()
        else if (displayId == 0) windows else emptyList()

    /** Display id that [w] belongs to (API 30+), else 0. */
    fun displayOf(w: android.view.accessibility.AccessibilityWindowInfo): Int {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) if (all.valueAt(i).any { it.id == w.id }) return all.keyAt(i)
        }
        return 0
    }

    /** Windows of every display the service can see (API 30+), else the default display's. */
    fun allWindows(): List<android.view.accessibility.AccessibilityWindowInfo> =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val all = windowsOnAllDisplays
            (0 until all.size()).flatMap { all.valueAt(it) }
        } else windows

    /** Only exposed, visible Kakao application roots. No activation, gestures, or fallback. */
    internal fun kakaoWindows(): List<KakaoWindow<AccessibilityNodeInfo>> =
        WindowInventory.kakaoWindows(this)

    /** [maxDepth] is the caller's optional cut; the default has no depth cap and the 2000-node budget bounds the tree. */
    fun dumpTree(maxDepth: Int = Int.MAX_VALUE): JSONObject {
        val root = activeOrTopRoot() ?: return JSONObject().put("error", "no active window")
        val remaining = intArrayOf(2000)
        val output = nodeToJson(root, 0, maxDepth.coerceAtLeast(1), remaining, HashSet<AccessibilityNodeInfo>().also { it.add(root) })
        output.put("treeNodeBudget", 2000)
        output.put("treeNodeCount", 2000 - remaining[0])
        output.put("treeTruncated", remaining[0] == 0)
        return output
    }

    private fun nodeToJson(node: AccessibilityNodeInfo, depth: Int, maxDepth: Int, remaining: IntArray,
                           seen: HashSet<AccessibilityNodeInfo>): JSONObject {
        if (remaining[0] <= 0) return JSONObject().put("truncated", true)
        remaining[0]--
        val o = JSONObject()
        o.put("packageName", node.packageName?.toString() ?: "")
        o.put("windowId", node.windowId)
        o.put("class", node.className?.toString() ?: "")
        o.put("text", ScreenSecret.nodeText(node.viewIdResourceName, node.text?.toString() ?: ""))
        o.put("desc", node.contentDescription?.toString() ?: "")
        o.put("id", node.viewIdResourceName ?: "")
        o.put("clickable", node.isClickable)
        o.put("editable", node.isEditable)
        o.put("scrollable", node.isScrollable)
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        o.put("bounds", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
        if (depth < maxDepth && remaining[0] > 0) {
            val kids = JSONArray()
            for (i in 0 until node.childCount) {
                if (remaining[0] <= 0) break
                val c = node.getChild(i) ?: continue
                if (!seen.add(c)) continue
                kids.put(nodeToJson(c, depth + 1, maxDepth, remaining, seen))
            }
            o.put("children", kids)
        } else if (node.childCount > 0) {
            o.put("truncated", true)
        }
        return o
    }

    /**
     * Bounded tree walk (same node budget/depth cap as [dumpTree]) matching a query against text,
     * content description OR view id, case-insensitively. [AccessibilityNodeInfo.findAccessibilityNodeInfosByText]
     * never matches view ids and can miss Compose/WebView nodes depending on how they expose their
     * accessibility tree, so every by-text lookup (find/click/type) goes through this walk instead.
     * An empty query matches every node, same as an unscoped lookup.
     */
    private fun matchNodes(
        root: AccessibilityNodeInfo,
        query: String,
        limit: Int,
        extra: (AccessibilityNodeInfo) -> Boolean = { true }
    ): List<AccessibilityNodeInfo> {
        val q = query.lowercase()
        val out = ArrayList<AccessibilityNodeInfo>()
        A11yLlmTools.walk(root, 2000) { _, node ->
            val text = ScreenSecret.nodeText(node.viewIdResourceName, node.text?.toString().orEmpty())
            val desc = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if ((q.isEmpty() || text.lowercase().contains(q) || desc.lowercase().contains(q) || id.lowercase().contains(q)) &&
                extra(node)) {
                out.add(node)
            }
            out.size < limit
        }
        return out
    }

    /** Find matching nodes, or return null if there is no active window to search. */
    fun findByText(query: String, limit: Int = 20): JSONArray? {
        val root = activeOrTopRoot() ?: return null
        // matchNodes treats "" as "every node" for its internal callers; a caller's blank query matches nothing
        if (query.isBlank()) return JSONArray()
        val out = JSONArray()
        for (n in matchNodes(root, query, limit)) {
            out.put(JSONObject().put("text", ScreenSecret.nodeText(n.viewIdResourceName, n.text?.toString() ?: "")).put("desc", n.contentDescription?.toString() ?: "")
                .put("id", n.viewIdResourceName ?: "").put("clickable", n.isClickable)
                .put("editable", n.isEditable).put("packageName", n.packageName?.toString() ?: "")
                .put("windowId", n.windowId))
        }
        return out
    }

    /** Click the first clickable node (or its clickable ancestor) matching the text, description or id. */
    fun clickByText(query: String): Boolean {
        if (query.isBlank()) return false
        val root = activeOrTopRoot() ?: return false
        val hit = matchNodes(root, query, 1).firstOrNull() ?: return false
        var n: AccessibilityNodeInfo? = hit
        while (n != null && !n.isClickable) n = n.parent
        return n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    /** Secondary displays can expose interactive windows without delivering a content event. */
    internal fun scanSecondarySkipAds() {
        if (Build.VERSION.SDK_INT < 30 || !YoutubeSkipAd.isEnabled(this)) return
        val snapshot = windowsOnAllDisplays
        var visibleTargetWindow = false
        val seen = StringBuilder() // diagnostic for the route note: what the service could see on each secondary display
        seen.append(" displays=").append((0 until snapshot.size()).map { snapshot.keyAt(it) })
        for (i in 0 until snapshot.size()) {
            if (!YoutubeSecondarySkipPolicy.isSecondary(snapshot.keyAt(i))) continue
            seen.append(" d").append(snapshot.keyAt(i)).append(':').append(snapshot.valueAt(i).size).append("w")
            for (window in snapshot.valueAt(i)) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = window.root ?: run { seen.append("(noroot)"); null } ?: continue
                val pkg = root.packageName?.toString() ?: continue
                if (root.windowId != window.id || !YoutubeSkipAd.targetPackageMatches(this, pkg)) continue
                visibleTargetWindow = true
                // Use this already-validated accessibility root, not a second cross-display snapshot.
                // Same exact-window, visible node and refresh checks as the event path. Never switches focus.
                if (clickSkipAdInRoot(pkg, window.id, root, secondary = true) == "action_dispatched") {
                    YoutubeSkipAd.recordPress(this)
                    skipRescan.cancel()
                }
            }
        }
        if (!visibleTargetWindow) {
            YoutubeSkipAd.noteFixtureRoute(this, packageName, "secondary_no_exposed_target_window" + seen)
            // Fixed stage name only: the display list above stays in the debug-only fixture route.
            YoutubeSkipAd.noteStage(secondary = true, stage = "source_root_unavailable")
        }
    }

    /** Automatic presses are bound to the exact window, never a coordinate or a focused fallback. */
    fun clickSkipAdForEvent(packageName: String, windowId: Int): String {
        if (!YoutubeSkipAd.targetPackageMatches(this, packageName)) return "not_a_target"
        fun stopped(stage: String): String = finishSkipAttempt(packageName, false, stage)
        if (windowId < 0) return stopped("event_without_window")
        fun matches(node: AccessibilityNodeInfo) =
            node.windowId == windowId && node.packageName?.toString() == packageName

        // Active root first, then the event's window on any display (DeX: YouTube inactive on the
        // external display). First match, not singleOrNull: a window can be listed more than once.
        val root = YoutubeSkipTarget.eventRoot(
            rootInActiveWindow, allWindows(), windowId,
            idOf = { it.id },
            isApplication = { it.type == AccessibilityWindowInfo.TYPE_APPLICATION },
            rootOf = { it.root },
            matches = ::matches
        ) ?: return stopped("source_root_unavailable")
        return clickSkipAdInRoot(packageName, windowId, root, secondary = false)
    }

    private fun finishSkipAttempt(pkg: String, secondary: Boolean, stage: String): String {
        YoutubeSkipAd.noteFixtureRoute(this, pkg, stage)
        if (pkg == YoutubeSkipAd.YOUTUBE_PACKAGE || DeviceChecks.isDebugBuild(this)) {
            YoutubeSkipAd.noteStage(secondary, stage)
        }
        return stage
    }

    private fun clickSkipAdInRoot(
        packageName: String,
        windowId: Int,
        root: AccessibilityNodeInfo,
        secondary: Boolean
    ): String {
        // The owner may switch off automation between snapshots.
        if (!YoutubeSkipAd.isEnabled(this)) return "switch_off"
        fun stopped(stage: String): String = finishSkipAttempt(packageName, secondary, stage)
        fun matches(node: AccessibilityNodeInfo) =
            node.windowId == windowId && node.packageName?.toString() == packageName
        if (!matches(root)) return stopped("source_root_unavailable")

        fun actionable(node: AccessibilityNodeInfo) =
            matches(node) && node.isVisibleToUser && node.isEnabled && node.isClickable
        // Bind the action to one accessible control. No screen-coordinate or containing-bounds
        // fallback: those can reach the wrong monitor or window after a focus change.
        val pick = YoutubeSkipTarget.pick(
            skipLabelNodes(root, ::matches),
            parentOf = { n -> n.parent?.takeIf(::matches) },
            actionable = ::actionable
        )
        val control = when (pick) {
            is YoutubeSkipTarget.Pick.Press -> pick.control
            is YoutubeSkipTarget.Pick.Stop -> return stopped(pick.stage)
        }
        if (skipPressGuard.recentlyPressed(control, SystemClock.elapsedRealtime())) return stopped("already_pressed")
        // Check again immediately before pressing; losing identity/visibility fails closed.
        if (!control.refresh() || !actionable(control)) return stopped("target_changed")
        // On a REAL external display the framework activates the window an accessibility action lands in, so the input focus moves to that
        // display (measured on CI runs 50506833775 / 50511575095 / 50514134667: ACTION_CLICK and a display-addressed tap gesture both do; an
        // ACCESSIBILITY_FOCUS restore does not bring it back). On the phone screen the press never moves focus. One code path: ACTION_CLICK.
        // The phone screen's focused app is noted just before the press and brought back only if the focus really moved (SkipAdFocusRestorePolicy).
        val previousFocus = displayZeroFocusBeforeSkip(windowId)
        if (!control.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return stopped("action_refused")
        skipPressGuard.notePressed(control, SystemClock.elapsedRealtime())
        if (previousFocus != null) scheduleFocusRestore(previousFocus)
        return finishSkipAttempt(packageName, secondary, "action_dispatched")
    }

    /** Application windows of every display, as the pure focus-restore rules read them. */
    private fun focusWindows(): List<SkipAdFocusRestorePolicy.Window> =
        WindowInventory.displays(this).flatMap { (display, windows) ->
            windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.map { w ->
                SkipAdFocusRestorePolicy.Window(display, w.root?.packageName?.toString(), w.title?.toString(), w.isFocused)
            }
        }

    /** Display id holding [windowId]'s window (API 30+), or 0 when it cannot be resolved or is the phone screen. */
    private fun windowDisplayId(windowId: Int): Int {
        if (Build.VERSION.SDK_INT < 30) return 0
        val all = windowsOnAllDisplays
        for (i in 0 until all.size()) if (all.valueAt(i).any { it.id == windowId }) return all.keyAt(i)
        return 0
    }

    /**
     * The display-0 app to bring back after a skip press into [windowId]'s window, or null when the press is on the phone
     * screen (never moves focus) or the focused app is excluded. Never waits: read before the press, used after it.
     */
    private fun displayZeroFocusBeforeSkip(windowId: Int): SkipAdFocusRestorePolicy.PreviousFocus? {
        val targetDisplay = windowDisplayId(windowId)
        if (targetDisplay <= 0) return null
        return SkipAdFocusRestorePolicy.snapshot(
            windows = focusWindows(),
            targetDisplayId = targetDisplay,
            ownApp = { it == packageName || it.startsWith("kr.kivilab.appbot") },
            targetPackage = { YoutubeSkipAd.targetPackageMatches(this, it) },
            sensitive = { pkg, label -> WkadbPolicy.looksFinancial(pkg, label) },
            launchable = { packageManager.getLaunchIntentForPackage(it) != null }
        )
    }

    private data class PendingFocusRestore(
        val token: Int,
        val previous: SkipAdFocusRestorePolicy.PreviousFocus,
        val startedAtMs: Long,
        var attempted: Boolean = false
    )

    @Volatile private var focusRestoreToken = 0
    @Volatile private var pendingFocusRestore: PendingFocusRestore? = null
    private val focusRestoreCheck = Runnable { checkFocusRestore() }

    private fun scheduleFocusRestore(previous: SkipAdFocusRestorePolicy.PreviousFocus) {
        val token = ++focusRestoreToken
        pendingFocusRestore = PendingFocusRestore(token, previous, SystemClock.elapsedRealtime())
        skipHandler.removeCallbacks(focusRestoreCheck)
        skipHandler.postDelayed(focusRestoreCheck, SkipAdFocusRestorePolicy.CHECK_DELAY_MS)
    }

    private fun cancelFocusRestore() {
        focusRestoreToken++
        pendingFocusRestore = null
        skipHandler.removeCallbacks(focusRestoreCheck)
    }

    /** Bounded wait for the asynchronous focus move; at most one restore is launched per press, a failure is not retried. */
    private fun checkFocusRestore() {
        val pending = pendingFocusRestore ?: return
        if (pending.token != focusRestoreToken) return
        if (getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) {
            pendingFocusRestore = null
            return
        }
        val after = focusWindows()
        if (SkipAdFocusRestorePolicy.phoneAppChanged(pending.previous, after)) {
            // The owner switched to another app on the phone screen: that choice wins over any restore.
            pendingFocusRestore = null
            return
        }
        val moved = SkipAdFocusRestorePolicy.focusMovedToExternalTarget(after) {
            YoutubeSkipAd.targetPackageMatches(this, it)
        }
        if (SkipAdFocusRestorePolicy.shouldRestore(pending.previous, moved, pending.attempted)) {
            pending.attempted = true
            pendingFocusRestore = null
            restoreDisplayZeroFocus(pending.previous)
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - pending.startedAtMs
        if (SkipAdFocusRestorePolicy.keepWaiting(pending.previous, moved, pending.attempted, elapsed)) {
            skipHandler.postDelayed(focusRestoreCheck, SkipAdFocusRestorePolicy.CHECK_DELAY_MS)
        } else {
            pendingFocusRestore = null
        }
    }

    /** Bring the saved app back to the phone screen (display 0), the same public path app_focus uses. */
    private fun restoreDisplayZeroFocus(previous: SkipAdFocusRestorePolicy.PreviousFocus) {
        try {
            val launch = packageManager.getLaunchIntentForPackage(previous.packageName) ?: return
            // NEW_TASK brings the app's existing task (with its current top screen) forward; no REORDER_TO_FRONT.
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 30) options.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY)
            startActivity(launch, options.toBundle())
            Log.i("AppBotSkipAd", "focus restore: display 0")
        } catch (_: Exception) {
            // Silent: the press already succeeded and the owner's screen stays where it is when Android refuses.
        }
    }

    /**
     * Visible, enabled, skip-labelled nodes of [root]'s window. The framework's own id and text
     * lookups run inside the app and are not bound by our walk's node budget (YouTube's player
     * overlay can sit deep under the watch page); the bounded walk is kept as the fallback for
     * labels those lookups miss.
     */
    private fun skipLabelNodes(
        root: AccessibilityNodeInfo,
        sameWindow: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        fun eligible(n: AccessibilityNodeInfo): Boolean {
            if (!sameWindow(n) || !n.isVisibleToUser || !n.isEnabled ||
                !YoutubeSkipAd.isSkipLabel(n.text, n.contentDescription, n.viewIdResourceName)) return false
            if (n.packageName?.toString() != YoutubeSkipAd.YOUTUBE_PACKAGE) return true
            return YoutubeSkipAd.isSkipViewId(n.viewIdResourceName) ||
                YoutubeSkipTarget.inPlayer(n, { it.parent?.takeIf(sameWindow) }, { it.viewIdResourceName })
        }
        val found = ArrayList<AccessibilityNodeInfo>()
        fun add(nodes: List<AccessibilityNodeInfo>?) {
            nodes?.forEach { n -> if (found.size < MAX_SKIP_HITS && eligible(n) && found.none { it == n }) found.add(n) }
        }
        for (id in YoutubeSkipAd.youtubeSkipViewIds) runCatching { add(root.findAccessibilityNodeInfosByViewId(id)) }
        for (word in YoutubeSkipAd.skipSearchWords) runCatching { add(root.findAccessibilityNodeInfosByText(word)) }
        if (found.isNotEmpty()) return found
        return matchNodes(root, "", MAX_SKIP_HITS, ::eligible)
    }

    /**
     * Press YouTube's skip-ad control. The button is often a non-clickable text/desc view inside the
     * player overlay, so: (1) the matching node itself, (2) its clickable ancestor, (3) any clickable
     * node whose bounds contain the match's centre (an overlay container that owns the touch).
     * Returns how it was pressed ("node" | "ancestor" | "bounds") or null.
     */
    /**
     * Root of [pkg]'s window for the skip search: the active window when it is that package, else the first
     * APPLICATION window of that package on any display. Only application windows are read: fetching the root
     * of the keyboard or system windows on every event disturbed typing in the emulator proof.
     */
    private fun skipAdRootOf(pkg: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active?.packageName?.toString() == pkg) return active
        for (w in allWindows()) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            if (r.packageName?.toString() == pkg) return r
        }
        return null
    }

    fun clickSkipAd(pkg: String? = null): String? {
        // Start from the window of the event's package, not the focused one: on DeX / split / freeform
        // the active window is often another app while YouTube plays unfocused.
        val root = (pkg?.let { skipAdRootOf(it) } ?: rootInActiveWindow) ?: return null
        if (!YoutubeSkipAd.targetPackageMatches(this, root.packageName?.toString())) return null
        val hit = matchNodes(root, "", 400) { YoutubeSkipAd.isSkipLabel(it.text, it.contentDescription, it.viewIdResourceName) }
            .firstOrNull() ?: return null
        if (hit.isClickable && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "node"
        var n: AccessibilityNodeInfo? = hit.parent
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "ancestor"
            n = n.parent
        }
        val r = android.graphics.Rect(); hit.getBoundsInScreen(r)
        val cx = r.centerX(); val cy = r.centerY()
        val owner = matchNodes(root, "", 2000) {
            val b = android.graphics.Rect(); it.getBoundsInScreen(b); it.isClickable && b.contains(cx, cy)
        }.firstOrNull()
        if (owner?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return "bounds"
        if (r.isEmpty) return null
        // Never synthesize a tap on AppBot's own screens: in debug fixture mode its own package is a
        // target, and Settings text like "광고 건너뛰기와 ..." would be tapped for real.
        if (hit.packageName?.toString() == packageName) return null
        // canPerformGestures is on again (owner 2026-12-14: remove restrictions he never ordered). The Kakao
        // fixture loss once blamed on it also happened with the flag off and was fixed in PR 841.
        // Last resort: tap the node's centre with a gesture (needs canPerformGestures).
        val path = android.graphics.Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
        val builder = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 50))
        // Tap on the display that actually holds the ad (DeX monitor), not the default one.
        if (android.os.Build.VERSION.SDK_INT >= 30) displayIdOfRoot(root)?.let { builder.setDisplayId(it) }
        return if (dispatchGesture(builder.build(), null, null)) "gesture" else null
    }

    /** Display id whose window list contains a window with this root's package and bounds, or null. */
    private fun displayIdOfRoot(root: AccessibilityNodeInfo): Int? {
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        val all = windowsOnAllDisplays
        val rb = android.graphics.Rect(); root.getBoundsInScreen(rb)
        for (i in 0 until all.size()) {
            for (w in all.valueAt(i)) {
                val wr = w.root ?: continue
                if (wr.packageName == root.packageName) {
                    val b = android.graphics.Rect(); wr.getBoundsInScreen(b)
                    if (b == rb) return all.keyAt(i)
                }
            }
        }
        return null
    }

    /** Never retarget, focus, inject keys, or retry after an unconfirmed write. */
    @Synchronized
    internal fun writeNodeText(request: NodeTextWrite): NodeWriteCode {
        fun inScope(n: AccessibilityNodeInfo?) =
            n?.packageName?.toString() == request.packageName && n?.windowId == request.windowId
        fun matches(n: AccessibilityNodeInfo) =
            inScope(n) && n.isEditable &&
                (n.viewIdResourceName == request.target || n.contentDescription?.toString() == request.target)
        fun eligible(n: AccessibilityNodeInfo) =
            n.isEnabled && n.isVisibleToUser && !n.isPassword &&
                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

        val root = activeOrTopRoot() ?: return NodeWriteCode.STALE_WINDOW
        if (!inScope(root)) return NodeWriteCode.STALE_WINDOW
        val candidates = ArrayList<AccessibilityNodeInfo>(2)
        val seen = HashSet<AccessibilityNodeInfo>()
        var remaining = 2000
        var complete = true
        fun walk(n: AccessibilityNodeInfo?) {
            if (candidates.size >= 2) return
            if (n == null) {
                complete = false
                return
            }
            if (!seen.add(n)) return
            if (remaining-- <= 0) {
                complete = false
                return
            }
            if (matches(n)) candidates.add(n)
            for (i in 0 until n.childCount) {
                if (candidates.size >= 2 || remaining <= 0) {
                    if (remaining <= 0) complete = false
                    break
                }
                walk(n.getChild(i))
            }
        }
        walk(root)
        if (candidates.size > 1) return NodeWriteCode.AMBIGUOUS_TARGET
        // a unique match is typed even when the walk was cut short; the search only reports INCOMPLETE_TREE when it found nothing
        if (!complete && candidates.isEmpty()) return NodeWriteCode.INCOMPLETE_TREE
        val node = candidates.singleOrNull() ?: return NodeWriteCode.TARGET_NOT_FOUND
        if (!node.refresh() || !matches(node)) return NodeWriteCode.STALE_TARGET
        if (!eligible(node)) return NodeWriteCode.UNSUPPORTED_TARGET
        val currentRoot = activeOrTopRoot()
        if (!inScope(currentRoot) || currentRoot != root) return NodeWriteCode.STALE_WINDOW

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, request.text)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return NodeWriteCode.WRITE_REJECTED
        // Android TextView exposes the hint (or null, if there is no hint) for an empty field.
        // Interpret this only after refreshing the exact same, still-eligible editable node.
        if (!node.refresh() || !matches(node) || !eligible(node) ||
            activeOrTopRoot() != root) {
            return NodeWriteCode.WRITE_UNVERIFIED
        }
        val readback = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return if (readback == request.text) NodeWriteCode.VERIFIED else NodeWriteCode.WRITE_UNVERIFIED
    }

    /** Scroll the first scrollable node forward or backward. */
    fun scroll(forward: Boolean): Boolean {
        val root = activeOrTopRoot() ?: return false
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val node = findFirstScrollable(root) ?: return false
        return node.performAction(action)
    }

    private fun findFirstScrollable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isScrollable) return n
        for (i in 0 until n.childCount) {
            n.getChild(i)?.let { c -> findFirstScrollable(c)?.let { return it } }
        }
        return null
    }

    /** System-level actions the phone UI offers (see McpServer.GLOBAL_ACTIONS for the exposed names). */
    fun globalAction(name: String): Boolean = when (name) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "power_dialog" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        "lock_screen" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        else -> false
    }
}
