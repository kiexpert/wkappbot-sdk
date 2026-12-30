package kr.kivilab.appbot

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Android binding of the opt-in AI app screen-session capture. All capture rules live in the pure
 * core ([AiAppSessionCaptureCore.kt]); this object only reads the owner's prefs, walks the
 * accessibility tree inside the bounded budget, drives the trailing debounce timer and exposes the
 * `ai_app_session_capture` settings/status tool.
 *
 * Default OFF: while `ai_app_session_capture/enabled` is false, every hook here returns after one
 * pref read — nothing is read from the screen, scheduled or written, and existing a11y behaviour is
 * unchanged. Files stay in the app's private files dir (`files/a11y_sessions/`); nothing is uploaded.
 */
internal object AiAppSessionCaptureHost {
    const val TOOL = "ai_app_session_capture"
    const val SESSION_DIR = "a11y_sessions"

    private val ACTIONS = listOf("status", "set_enabled", "allowlist_add", "allowlist_remove", "allowlist_clear", "set_mode", "set_debounce_ms")
    private val MODES = listOf("metadata_only", "summary")

    private val handler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var core: AiAppSessionCaptureCore? = null
    private var writerKey: String? = null
    private var pendingSettle: Runnable? = null
    private var pendingPackage: String? = null
    private var pendingWindowId: Int = -1

    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(AiAppSessionCaptureCore.KEY_ENABLED, false)

    fun readConfig(ctx: Context): AiAppCaptureConfig {
        val p = prefs(ctx)
        return AiAppCaptureConfig(
            enabled = p.getBoolean(AiAppSessionCaptureCore.KEY_ENABLED, false),
            allowlist = AiAppAllowlist.parse(p.getString(AiAppSessionCaptureCore.KEY_ALLOWLIST, "")),
            debounceMs = p.getLong(AiAppSessionCaptureCore.KEY_DEBOUNCE_MS, AiAppSessionCaptureCore.DEFAULT_DEBOUNCE_MS)
                .coerceIn(0L, 5_000L),
            mode = AiAppCaptureMode.parse(p.getString(AiAppSessionCaptureCore.KEY_MODE, null)),
            maxFileBytes = p.getLong(AiAppSessionCaptureCore.KEY_MAX_FILE_BYTES, AiAppSessionCaptureCore.DEFAULT_MAX_FILE_BYTES)
                .coerceIn(1_024L, 16L * 1024 * 1024),
            maxRotatedFiles = p.getInt(AiAppSessionCaptureCore.KEY_MAX_ROTATED_FILES, AiAppSessionCaptureCore.DEFAULT_MAX_ROTATED_FILES)
                .coerceIn(0, 20),
        )
    }

    @Synchronized
    private fun coreFor(ctx: Context, cfg: AiAppCaptureConfig): AiAppSessionCaptureCore {
        val key = "${cfg.maxFileBytes}/${cfg.maxRotatedFiles}"
        val existing = core
        if (existing != null && writerKey == key) {
            existing.updateConfig(cfg)
            return existing
        }
        val dir = File(ctx.applicationContext.filesDir, SESSION_DIR)
        val writer = AiAppSessionJsonlWriter(dir, maxFileBytes = cfg.maxFileBytes, maxRotatedFiles = cfg.maxRotatedFiles)
        // Continue seq from the last line on disk so a new process does not restart numbering.
        val created = AiAppSessionCaptureCore(writer, cfg, writer.lastSeq())
        core = created
        writerKey = key
        return created
    }

    /** App start / on-load hook: builds the writer only when the owner turned capture on. */
    fun onAppStart(ctx: Context) {
        if (!isEnabled(ctx)) return
        runCatching { coreFor(ctx, readConfig(ctx)) }
    }

    /** Accessibility service connected hook (same no-op when OFF). */
    fun onServiceConnected(service: AppBotA11yService) = onAppStart(service)

    /** Service went away: drop the pending debounce timer; the bounded session file stays. */
    @Synchronized fun detach() {
        pendingSettle?.let { handler.removeCallbacks(it) }
        pendingSettle = null
        pendingPackage = null
        pendingWindowId = -1
    }

    /**
     * Called from AppBotA11yService.onAccessibilityEvent for every event. Only window-state and
     * window-content events from an allowlisted package arm the trailing debounce; the screen tree
     * is read only after the window has been quiet for the full debounce window.
     */
    fun onAccessibilityEvent(service: AppBotA11yService, event: AccessibilityEvent?) {
        if (!isEnabled(service) || event == null) return
        val type = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> AiAppSessionCaptureCore.EVENT_WINDOW_STATE_CHANGED
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> AiAppSessionCaptureCore.EVENT_WINDOW_CONTENT_CHANGED
            else -> return
        }
        val pkg = event.packageName?.toString() ?: return
        val cfg = readConfig(service)
        val c = coreFor(service, cfg)
        val decision = c.onEvent(System.currentTimeMillis(), pkg, type)
        if (decision is CaptureDecision.Schedule) scheduleSettle(service, decision.delayMs, pkg, event.windowId)
    }

    private fun scheduleSettle(service: AppBotA11yService, delayMs: Long, pkg: String, windowId: Int) {
        synchronized(this) {
            pendingSettle?.let { handler.removeCallbacks(it) }
            pendingPackage = pkg
            pendingWindowId = windowId
            val task = Runnable {
                synchronized(this@AiAppSessionCaptureHost) { pendingSettle = null }
                runCatching { settleNow(service) }
            }
            pendingSettle = task
            handler.postDelayed(task, delayMs.coerceAtLeast(0L))
        }
    }

    private fun settleNow(service: AppBotA11yService) {
        val ctx = service.applicationContext
        val cfg = readConfig(ctx)
        val c = coreFor(ctx, cfg)
        val (pkg, windowId) = synchronized(this) { (pendingPackage ?: return) to pendingWindowId }
        val decision = c.settle(System.currentTimeMillis()) { readSnapshot(service, pkg, windowId) }
        if (decision is CaptureDecision.Schedule) scheduleSettle(service, decision.delayMs, pkg, windowId)
    }

    /** The root of [pkg]'s window: the event's window when it matches, else the active or any application window of that package. */
    private fun findRoot(service: AppBotA11yService, pkg: String, windowId: Int): AccessibilityNodeInfo? {
        val active = service.rootInActiveWindow
        if (windowId >= 0) {
            if (active != null && active.windowId == windowId && active.packageName?.toString() == pkg) return active
            for (w in service.allWindows()) {
                if (w.id != windowId || w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == pkg) return r
            }
        }
        if (active != null && active.packageName?.toString() == pkg) return active
        for (w in service.allWindows()) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            if (r.packageName?.toString() == pkg) return r
        }
        return null
    }

    /**
     * Bounded tree walk into a neutral snapshot: at most DEFAULT_MAX_NODES nodes and
     * DEFAULT_MAX_DEPTH levels; stopping early sets `truncated`. Only nodes of [pkg] contribute
     * text (a foreign embedded node still counts and still raises its password flag). Node text
     * goes through ScreenSecret so a live pairing code is never read. The walk never touches
     * pixels. Android's accessibility API does not expose another window's FLAG_SECURE flag
     * (issuetracker 240792402), so `isSecureWindow` stays false here; the core's FLAG_SECURE gate
     * is honoured whenever the host knows the surface is secure, and on the phone the password
     * flag, sensitive view-id/label heuristics, editable-value suppression and the allowlist carry
     * the guard.
     */
    private fun readSnapshot(service: AppBotA11yService, pkg: String, windowId: Int): ScreenSnapshot? {
        val root = findRoot(service, pkg, windowId) ?: return null
        val maxNodes = AiAppSessionCaptureCore.DEFAULT_MAX_NODES
        val maxDepth = AiAppSessionCaptureCore.DEFAULT_MAX_DEPTH
        val nodes = ArrayList<A11yScreenNode>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        var truncated = false
        while (stack.isNotEmpty()) {
            if (visited >= maxNodes) {
                truncated = true
                break
            }
            val (node, depth) = stack.removeLast()
            visited++
            val same = node.packageName?.let { it.toString() == pkg } ?: true
            nodes.add(
                A11yScreenNode(
                    text = if (same) ScreenSecret.nodeText(node.viewIdResourceName, node.text?.toString().orEmpty()) else "",
                    desc = if (same) node.contentDescription?.toString().orEmpty() else "",
                    id = if (same) node.viewIdResourceName.orEmpty() else "",
                    editable = node.isEditable,
                    password = node.isPassword,
                )
            )
            if (depth >= maxDepth) {
                if (node.childCount > 0) truncated = true
                continue
            }
            for (i in node.childCount - 1 downTo 0) {
                if (visited + stack.size >= maxNodes) {
                    truncated = true
                    break
                }
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                stack.addLast(child to depth + 1)
            }
        }
        return ScreenSnapshot(packageName = pkg, windowId = root.windowId, isSecureWindow = false, nodes = nodes, truncated = truncated)
    }

    // ---- MCP settings / status tool (app_settings style) --------------------------------------------------------

    fun schema(): JSONObject = JSONObject()
        .put("name", TOOL)
        .put("description",
            "Opt-in, local-only capture of screen updates from allowlisted AI apps (default OFF) into a bounded JSONL " +
                "session file (schema wk_a11y_session/v1) under the app's private files dir. Reads package and skip " +
                "counters only; status never carries screen text. Actions: status | set_enabled (enabled) | " +
                "allowlist_add (package) | allowlist_remove (package) | allowlist_clear | set_mode (mode: metadata_only|summary) | " +
                "set_debounce_ms (debounce_ms 50..5000). Add the assistant app package the owner names (for example a chat " +
                "app such as com.pickle.client); nothing is allowlisted by default and system, settings, store, Play services " +
                "and AppBot packages are refused. metadata_only (default) writes hash and counts only; summary adds a " +
                "bounded, whitespace-collapsed, deduplicated text of non-input nodes.")
        .put("inputSchema", JSONObject().put("type", "object")
            .put("properties", JSONObject()
                .put("action", JSONObject().put("type", "string").put("enum", JSONArray(ACTIONS)))
                .put("enabled", JSONObject().put("type", "boolean"))
                .put("package", JSONObject().put("type", "string").put("description", "Android package name of the AI app to allowlist, e.g. com.pickle.client"))
                .put("mode", JSONObject().put("type", "string").put("enum", JSONArray(MODES)))
                .put("debounce_ms", JSONObject().put("type", "integer").put("minimum", 50).put("maximum", 5000)))
            .put("required", JSONArray(listOf("action")))
            .put("additionalProperties", false))
        .put("annotations", JSONObject().put("readOnlyHint", false)
            .put("destructiveHint", false).put("openWorldHint", false).put("idempotentHint", true))

    fun call(ctx: Context, args: JSONObject): JSONObject {
        val action = args.opt("action") as? String ?: return error(ctx, "invalid_arguments")
        val p = prefs(ctx)
        return when (action) {
            "status" -> if (args.length() == 1) okStatus(ctx) else error(ctx, "invalid_arguments")
            "set_enabled" -> {
                val enabled = args.opt("enabled") as? Boolean
                if (enabled == null || args.length() != 2) return error(ctx, "invalid_arguments")
                if (!enabled) detach()
                p.edit().putBoolean(AiAppSessionCaptureCore.KEY_ENABLED, enabled).apply()
                if (enabled) onAppStart(ctx)
                okStatus(ctx).put("accepted", true).put("setting", "enabled").put("requestedEnabled", enabled)
            }
            "allowlist_add" -> {
                val raw = args.opt("package") as? String
                if (raw == null || args.length() != 2) return error(ctx, "invalid_arguments")
                val current = AiAppAllowlist.parse(p.getString(AiAppSessionCaptureCore.KEY_ALLOWLIST, ""))
                val next = AiAppAllowlist.add(current, raw) ?: return error(ctx, "invalid_or_denied_package")
                p.edit().putString(AiAppSessionCaptureCore.KEY_ALLOWLIST, AiAppAllowlist.store(next)).apply()
                okStatus(ctx).put("accepted", true)
            }
            "allowlist_remove" -> {
                val raw = args.opt("package") as? String
                if (raw == null || args.length() != 2) return error(ctx, "invalid_arguments")
                val current = AiAppAllowlist.parse(p.getString(AiAppSessionCaptureCore.KEY_ALLOWLIST, ""))
                val next = AiAppAllowlist.remove(current, raw)
                p.edit().putString(AiAppSessionCaptureCore.KEY_ALLOWLIST, AiAppAllowlist.store(next)).apply()
                okStatus(ctx).put("accepted", true)
            }
            "allowlist_clear" -> {
                if (args.length() != 1) return error(ctx, "invalid_arguments")
                p.edit().putString(AiAppSessionCaptureCore.KEY_ALLOWLIST, "").apply()
                okStatus(ctx).put("accepted", true)
            }
            "set_mode" -> {
                val mode = (args.opt("mode") as? String)?.trim()?.lowercase()
                if (mode == null || mode !in MODES || args.length() != 2) return error(ctx, "invalid_arguments")
                p.edit().putString(AiAppSessionCaptureCore.KEY_MODE, mode).apply()
                okStatus(ctx).put("accepted", true)
            }
            "set_debounce_ms" -> {
                val ms = (args.opt("debounce_ms") as? Number)?.toLong()
                if (ms == null || ms !in 50L..5000L || args.length() != 2) return error(ctx, "invalid_arguments")
                p.edit().putLong(AiAppSessionCaptureCore.KEY_DEBOUNCE_MS, ms).apply()
                okStatus(ctx).put("accepted", true)
            }
            else -> error(ctx, "invalid_action")
        }
    }

    private fun okStatus(ctx: Context): JSONObject {
        val cfg = readConfig(ctx)
        return coreFor(ctx, cfg).statusJson()
            .put("ok", true)
            .put("storage", "files/$SESSION_DIR/${AiAppSessionJsonlWriter.DEFAULT_FILE_NAME}")
    }

    private fun error(ctx: Context, code: String): JSONObject = okStatus(ctx).put("ok", false).put("error", code)
}
