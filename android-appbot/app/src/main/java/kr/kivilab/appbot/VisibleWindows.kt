package kr.kivilab.appbot

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Act on one currently exposed application window, not global focus or raw coordinates.
 * Window discovery (a11y_windows, a11y_window_tree) lives in [WindowInventory]; this object only
 * adds the exact-window click and capture tools that take the IDs those tools return.
 */
internal object VisibleWindows {
    val names = setOf("a11y_window_click", "a11y_window_screenshot")
    /** In-process only (WindowInspectLab): the MCP tools of these names are WindowInventory's structure-only ones. */
    private val labNames = setOf("a11y_windows", "a11y_window_tree")
    private const val MAX_WINDOWS = 48
    private const val MAX_NODES = 600
    private const val MAX_DEPTH = 22
    private const val PREFS = "appbot_window_capture"
    private const val CAPTURE_ENABLED = "enabled"
    private val captureSlot = Semaphore(1)
    private val direct = java.util.concurrent.Executor { it.run() }

    private data class Key(val pkg: String, val display: Int, val window: Int)
    private data class Target(val key: Key, val window: AccessibilityWindowInfo, val root: AccessibilityNodeInfo)
    private data class Walk(var remaining: Int = MAX_NODES, var limited: Boolean = false, var sensitive: Boolean = false)

    fun captureEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(CAPTURE_ENABLED, false)
    fun setCaptureEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(CAPTURE_ENABLED, enabled).apply()
    }

    fun tools(): List<JSONObject> = names.map { name ->
        val props = JSONObject()
        val required = JSONArray()
        listOf("packageName" to "string", "displayId" to "integer", "windowId" to "integer").forEach { (k, type) ->
            props.put(k, JSONObject().put("type", type))
            required.put(k)
        }
        if (name == "a11y_window_click") {
            props.put("viewId", JSONObject().put("type", "string"))
            required.put("viewId")
        }
        val desc = when (name) {
            "a11y_window_click" -> "Click one visible, enabled, unambiguous exact view ID in the specified application window. Never switches to the active window as a fallback."
            else -> "Capture only the specified application window on Android 14+, if the owner enabled window capture and Android permits it."
        }
        JSONObject().put("name", name).put("description", desc)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", name != "a11y_window_click")
                .put("destructiveHint", name == "a11y_window_click").put("openWorldHint", true))
    }
    private fun text(value: JSONObject, error: Boolean = false): JSONObject = JSONObject()
        .put("isError", error).put("content", JSONArray().put(JSONObject().put("type", "text").put("text", value.toString())))
    private fun failure(reason: String) = text(JSONObject().put("ok", false).put("error", reason), true)

    fun call(ctx: Context, name: String, a: JSONObject): JSONObject {
        val svc = AppBotA11yService.instance ?: return failure("accessibility_unavailable")
        if (name == "a11y_windows") {
            if (a.length() != 0) return failure("unexpected_arguments")
            val list = JSONArray()
            all(svc).forEach { list.put(metadata(it)) }
            return text(JSONObject().put("windows", list).put("limit", MAX_WINDOWS))
        }
        if (name !in names && name !in labNames) return failure("unknown_tool")
        val pkg = a.opt("packageName") as? String ?: return failure("invalid_target")
        val display = a.opt("displayId") as? Int ?: return failure("invalid_target")
        val window = a.opt("windowId") as? Int ?: return failure("invalid_target")
        if (pkg.isBlank() || pkg.length > 210 || display < 0 || window < 0 ||
            a.length() != if (name == "a11y_window_click") 4 else 3) return failure("invalid_target")
        val key = Key(pkg, display, window)
        val t = resolve(svc, key) ?: return failure("target_not_exposed")
        return when (name) {
            "a11y_window_tree" -> {
                val w = Walk()
                val root = render(t.root, key, w, 0) ?: return failure("target_not_exposed")
                text(metadata(t).put("tree", root).put("truncated", w.limited))
            }
            "a11y_window_click" -> click(svc, key, a.opt("viewId") as? String ?: "")
            else -> capture(ctx, svc, key)
        }
    }

    private fun allowedPackage(pkg: String) = pkg !in setOf(
        "android", "com.android.systemui", "com.android.settings", "com.android.vending",
        "com.samsung.android.packageinstaller", "com.samsung.android.permissioncontroller"
    ) && !pkg.endsWith(".packageinstaller") && !pkg.endsWith(".permissioncontroller") &&
        !pkg.endsWith(".credentialmanager")

    private fun all(svc: AppBotA11yService): List<Target> {
        val output = ArrayList<Target>()
        fun append(display: Int, list: List<AccessibilityWindowInfo>) {
            for (item in list) {
                if (output.size >= MAX_WINDOWS) return
                if (item.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = item.root ?: continue
                val pkg = root.packageName?.toString() ?: continue
                if (pkg == svc.packageName || !allowedPackage(pkg) || root.windowId != item.id || !root.isVisibleToUser) continue
                output.add(Target(Key(pkg, display, item.id), item, root))
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val windows = svc.windowsOnAllDisplays
            for (i in 0 until windows.size()) append(windows.keyAt(i), windows.valueAt(i))
        } else append(0, svc.windows)
        return output
    }

    private fun resolve(svc: AppBotA11yService, key: Key): Target? = all(svc).singleOrNull { it.key == key }
    private fun metadata(t: Target): JSONObject {
        val rect = Rect().also { t.window.getBoundsInScreen(it) }
        return JSONObject().put("packageName", t.key.pkg).put("displayId", t.key.display).put("windowId", t.key.window)
            .put("active", t.window.isActive).put("focused", t.window.isFocused)
            .put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
    }
    private fun own(node: AccessibilityNodeInfo, key: Key): Boolean =
        node.isVisibleToUser && node.packageName?.toString() == key.pkg && node.windowId == key.window

    private fun sensitive(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)

    private fun render(node: AccessibilityNodeInfo, key: Key, w: Walk, depth: Int): JSONObject? {
        if (w.remaining-- <= 0 || depth > MAX_DEPTH) { w.limited = true; return null }
        if (!own(node, key)) return null
        if (sensitive(node)) return JSONObject().put("redacted", true)
        val children = JSONArray()
        for (i in 0 until node.childCount) {
            if (w.remaining <= 0) { w.limited = true; break }
            node.getChild(i)?.let { render(it, key, w, depth + 1)?.let { child -> children.put(child) } }
        }
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        return JSONObject().put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            .put("editable", node.isEditable).put("focused", node.isFocused)
            .put("checkable", node.isCheckable).put("checked", node.isChecked)
            .put("class", node.className?.toString().orEmpty())
            .put("viewId", node.viewIdResourceName.orEmpty()).put("text", node.text?.toString().orEmpty().take(256))
            .put("description", node.contentDescription?.toString().orEmpty().take(256))
            .put("enabled", node.isEnabled).put("clickable", node.isClickable).put("children", children)
    }

    private fun visit(node: AccessibilityNodeInfo, key: Key, w: Walk, depth: Int, f: (AccessibilityNodeInfo) -> Unit) {
        if (w.remaining-- <= 0 || depth > MAX_DEPTH) { w.limited = true; return }
        if (!own(node, key)) return
        if (sensitive(node)) { w.sensitive = true; return }
        f(node)
        for (i in 0 until node.childCount) {
            if (w.remaining <= 0) { w.limited = true; break }
            node.getChild(i)?.let { visit(it, key, w, depth + 1, f) }
        }
    }

    private fun click(svc: AppBotA11yService, key: Key, id: String): JSONObject {
        if (id.isBlank() || id.length > 240) return failure("exact_view_id_required")
        val t = resolve(svc, key) ?: return failure("target_not_exposed")
        val w = Walk()
        val nodes = ArrayList<AccessibilityNodeInfo>(2)
        visit(t.root, key, w, 0) { n ->
            if (n.viewIdResourceName == id) nodes.add(n)
        }
        if (w.limited) return failure("target_scan_incomplete")
        val n = nodes.singleOrNull() ?: return failure(if (nodes.isEmpty()) "node_not_found" else "node_ambiguous")
        if (resolve(svc, key) == null || !n.refresh() || !own(n, key) || sensitive(n) ||
            n.viewIdResourceName != id || !n.isEnabled || !n.isClickable ||
            n.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        ) return failure("target_changed_or_not_clickable")
        if (!n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return failure("android_refused_action")
        return text(metadata(t).put("ok", true).put("viewId", id))
    }

    private fun capture(ctx: Context, svc: AppBotA11yService, key: Key): JSONObject {
        if (Build.VERSION.SDK_INT < 34) return failure("window_capture_needs_android_14")
        if (!captureEnabled(ctx)) return failure("owner_window_capture_disabled")
        if (!captureSlot.tryAcquire()) return failure("window_capture_busy")
        try {
            val t = resolve(svc, key) ?: return failure("target_not_exposed")
            val w = Walk()
            visit(t.root, key, w, 0) {}
            if (w.sensitive || w.limited) return failure("window_contains_unverified_or_sensitive_content")
            val await = CompletableFuture<JSONObject>()
            svc.takeScreenshotOfWindow(key.window, direct, object : AccessibilityService.TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) {
                    val reason = if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                        "android_protected_window" else "android_window_capture_refused_$errorCode"
                    await.complete(failure(reason))
                }
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    try {
                        val fresh = resolve(svc, key)
                        if (await.isDone || !captureEnabled(ctx) || fresh == null) {
                            await.complete(failure("target_changed_or_capture_revoked"))
                            return
                        }
                        val post = Walk()
                        visit(fresh.root, key, post, 0) {}
                        if (post.sensitive || post.limited) {
                            await.complete(failure("window_contains_unverified_or_sensitive_content"))
                            return
                        }
                        val source = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            ?: throw IllegalStateException("missing_bitmap")
                        try {
                            val scale = (1024.0 / maxOf(source.width, source.height)).coerceAtMost(1.0)
                            val sized = Bitmap.createScaledBitmap(source,
                                (source.width * scale).toInt().coerceAtLeast(1), (source.height * scale).toInt().coerceAtLeast(1), true)
                            try {
                                val bytes = ByteArrayOutputStream()
                                if (!sized.compress(Bitmap.CompressFormat.PNG, 100, bytes) || bytes.size() > 768 * 1024)
                                    throw IllegalStateException("capture_too_large")
                                val image = JSONObject().put("type", "image").put("mimeType", "image/png")
                                    .put("data", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
                                await.complete(JSONObject().put("isError", false)
                                    .put("content", JSONArray().put(image).put(JSONObject().put("type", "text")
                                        .put("text", metadata(t).put("width", sized.width).put("height", sized.height).toString()))))
                            } finally { if (sized !== source) sized.recycle() }
                        } finally { source.recycle() }
                    } catch (_: Exception) { await.complete(failure("window_capture_encoding_failed")) }
                    finally { buffer.close() }
                }
            })
            return try { await.get(3, TimeUnit.SECONDS) } catch (_: Exception) {
                await.cancel(false)
                failure("window_capture_timeout")
            }
        } catch (_: Exception) { return failure("android_window_capture_refused") }
        finally { captureSlot.release() }
    }
}
