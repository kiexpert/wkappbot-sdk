package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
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
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposes the foreground window as a JSON tree and performs actions on it.
 * Every action is focusless: it works on AccessibilityNodeInfo, never on coordinates first.
 */
class AppBotA11yService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AppBotA11yService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppReplacedReceiver.finishRelaunchFromA11y(applicationContext)
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Tree is read on demand by the MCP server; no event caching here.
        // Skip-ad is the one thing driven by the event stream itself, not polled on demand: the
        // button must be pressed the moment it appears, not whenever an AI next happens to call
        // a11y_tree.
        if (YoutubeSkipAd.targetPackageMatches(this, event?.packageName?.toString())) {
            YoutubeSkipAd.maybeSkip(this, this)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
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

    /** Windows of every display the service can see (API 30+), else the default display's. */
    fun allWindows(): List<android.view.accessibility.AccessibilityWindowInfo> =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val all = windowsOnAllDisplays
            (0 until all.size()).flatMap { all.valueAt(it) }
        } else windows

    /** Display id of the first window of [pkg], or null when no window of it is visible to the service. */
    fun displayOfPackage(pkg: String): Int? {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) {
                if (all.valueAt(i).any { it.root?.packageName?.toString() == pkg }) return all.keyAt(i)
            }
            return null
        }
        return if (windows.any { it.root?.packageName?.toString() == pkg }) 0 else null
    }

    fun dumpTree(maxDepth: Int = 32): JSONObject {
        val root = rootInActiveWindow ?: return JSONObject().put("error", "no active window")
        val remaining = intArrayOf(2000)
        val output = nodeToJson(root, 0, maxDepth.coerceIn(1, 32), remaining)
        output.put("treeNodeBudget", 2000)
        output.put("treeNodeCount", 2000 - remaining[0])
        output.put("treeTruncated", remaining[0] == 0)
        return output
    }

    private fun nodeToJson(node: AccessibilityNodeInfo, depth: Int, maxDepth: Int, remaining: IntArray): JSONObject {
        if (remaining[0] <= 0) return JSONObject().put("truncated", true)
        remaining[0]--
        val o = JSONObject()
        o.put("packageName", node.packageName?.toString() ?: "")
        o.put("windowId", node.windowId)
        o.put("class", node.className?.toString() ?: "")
        o.put("text", node.text?.toString() ?: "")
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
                node.getChild(i)?.let { kids.put(nodeToJson(it, depth + 1, maxDepth, remaining)) }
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
        val remaining = intArrayOf(2000)
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (remaining[0] <= 0 || out.size >= limit) return
            remaining[0]--
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if ((q.isEmpty() || text.lowercase().contains(q) || desc.lowercase().contains(q) || id.lowercase().contains(q)) &&
                extra(node)) {
                out.add(node)
            }
            if (depth >= 32) return
            for (i in 0 until node.childCount) {
                if (remaining[0] <= 0 || out.size >= limit) return
                node.getChild(i)?.let { walk(it, depth + 1) }
            }
        }
        walk(root, 0)
        return out
    }

    /** Find nodes whose text, description or view id contains the query. */
    fun findByText(query: String, limit: Int = 20): JSONArray {
        val out = JSONArray()
        val root = rootInActiveWindow ?: return out
        for (n in matchNodes(root, query, limit)) {
            out.put(JSONObject().put("text", n.text?.toString() ?: "").put("desc", n.contentDescription?.toString() ?: "")
                .put("id", n.viewIdResourceName ?: "").put("clickable", n.isClickable)
                .put("editable", n.isEditable).put("packageName", n.packageName?.toString() ?: "")
                .put("windowId", n.windowId))
        }
        return out
    }

    /** Click the first clickable node (or its clickable ancestor) matching the text, description or id. */
    fun clickByText(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val hit = matchNodes(root, query, 1).firstOrNull() ?: return false
        var n: AccessibilityNodeInfo? = hit
        while (n != null && !n.isClickable) n = n.parent
        return n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    /**
     * Press YouTube's skip-ad control. The button is often a non-clickable text/desc view inside the
     * player overlay, so: (1) the matching node itself, (2) its clickable ancestor, (3) any clickable
     * node whose bounds contain the match's centre (an overlay container that owns the touch).
     * Returns how it was pressed ("node" | "ancestor" | "bounds") or null.
     */
    fun clickSkipAd(): String? {
        val root = rootInActiveWindow ?: return null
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
        // Last resort: tap the node's centre with a gesture (needs canPerformGestures).
        val path = android.graphics.Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build()
        return if (dispatchGesture(gesture, null, null)) "gesture" else null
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

        val root = rootInActiveWindow ?: return NodeWriteCode.STALE_WINDOW
        if (!inScope(root)) return NodeWriteCode.STALE_WINDOW
        val candidates = ArrayList<AccessibilityNodeInfo>(2)
        var remaining = 2000
        var complete = true
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (candidates.size >= 2) return
            if (n == null || remaining-- <= 0 || depth > 32) {
                complete = false
                return
            }
            if (matches(n)) candidates.add(n)
            for (i in 0 until n.childCount) {
                if (candidates.size >= 2 || remaining <= 0) {
                    if (remaining <= 0) complete = false
                    break
                }
                walk(n.getChild(i), depth + 1)
            }
        }
        walk(root, 0)
        if (candidates.size > 1) return NodeWriteCode.AMBIGUOUS_TARGET
        if (!complete) return NodeWriteCode.INCOMPLETE_TREE
        val node = candidates.singleOrNull() ?: return NodeWriteCode.TARGET_NOT_FOUND
        if (!node.refresh() || !matches(node)) return NodeWriteCode.STALE_TARGET
        if (!eligible(node)) return NodeWriteCode.UNSUPPORTED_TARGET
        val currentRoot = rootInActiveWindow
        if (!inScope(currentRoot) || currentRoot != root) return NodeWriteCode.STALE_WINDOW

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, request.text)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return NodeWriteCode.WRITE_REJECTED
        // Android TextView exposes the hint (or null, if there is no hint) for an empty field.
        // Interpret this only after refreshing the exact same, still-eligible editable node.
        if (!node.refresh() || !matches(node) || !eligible(node) ||
            rootInActiveWindow != root) {
            return NodeWriteCode.WRITE_UNVERIFIED
        }
        val readback = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return if (readback == request.text) NodeWriteCode.VERIFIED else NodeWriteCode.WRITE_UNVERIFIED
    }

    /** Scroll the first scrollable node forward or backward. */
    fun scroll(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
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
