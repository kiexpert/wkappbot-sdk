package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject

/**
 * Version of the host API the JS core may call. A core whose manifest minHostApi is higher is skipped until the APK is updated.
 * Bump it only when an op is removed or changes meaning; adding an op keeps the number.
 */
const val HOST_API_VERSION = 1

/**
 * The one object the JS core sees as `host`. QuickJS binds an interface: no overloads and no super interfaces.
 * Every capability (a11y, IME, SAF, permissions, core update) is one op name below call().
 */
interface HostBridge {
    /** One host operation with a JSON object of arguments; returns {"text":"...","isError":false}. Never throws. */
    fun call(op: String, argsJson: String): String

    fun apiVersion(): Int

    /** Slot i of the pending core call, set by CoreRuntime before it evaluates core.callTool(host.arg(0), host.arg(1)). */
    fun arg(i: Int): String
}

private val STORAGE_TOOL_OF = mapOf(
    "saf.grant" to "saf_grant", "saf.revoke" to "saf_revoke", "saf.list" to "saf_list", "saf.read" to "saf_read",
    "saf.write" to "saf_write", "perm.status" to "perm_status", "perm.request" to "perm_request",
)

/** The Kotlin side of the porting layer: native capabilities only. Tool registry and tool logic live in the JS core. */
class HostApi(private val ctx: Context) : HostBridge {
    @Volatile
    var pending: Array<String> = emptyArray()

    /** The caller session the harness gate is judging right now (set by CoreRuntime.review around core.review, null otherwise): the trail.* ops. */
    @Volatile
    var trail: TrailScope? = null

    override fun apiVersion(): Int = HOST_API_VERSION

    override fun arg(i: Int): String = pending.getOrElse(i) { "" }

    override fun call(op: String, argsJson: String): String {
        val a = try {
            JSONObject(if (argsJson.isBlank()) "{}" else argsJson)
        } catch (e: Exception) {
            return reply("bad arguments: ${e.message}", true)
        }
        return try {
            dispatch(op, a)
        } catch (e: Exception) {
            reply("host op $op failed: ${e.message}", true)
        }
    }

    private fun reply(text: String, isError: Boolean): String =
        JSONObject().put("text", text).put("isError", isError).toString()

    private fun dispatch(op: String, a: JSONObject): String {
        if (op.startsWith("a11y.")) return a11y(op, a)
        if (op.startsWith("ime.")) return ime(op, a)
        if (op.startsWith("core.")) return core(op, a)
        if (op.startsWith("trail.")) {
            val scope = trail ?: return reply("no harness gate in flight", true)
            val (text, isError) = scope.op(op, a)
            return reply(text, isError)
        }
        val tool = STORAGE_TOOL_OF[op] ?: return reply("unknown host op: $op", true)
        val out = StorageTools.call(ctx, tool, a) ?: return reply("unknown host op: $op", true)
        return reply(out, out.contains("\"ok\":false"))
    }

    private fun a11y(op: String, a: JSONObject): String {
        if (op == "a11y.type") {
            if (NodeTextWrite.parse(a) == null) {
                val out = A11yLlmTools.call(ctx, "a11y_type", a) ?: return reply("a11y_type is unavailable", true)
                return reply(out, out.contains("\"ok\":false"))
            }
            val result = performNodeTextWrite(AppBotA11yService.instance, a)
            return reply(result.json(), !result.ok)
        }
        val svc = AppBotA11yService.instance
            ?: return reply("Accessibility service is not enabled. Enable WKAppBot in Settings > Accessibility.", true)
        val v: Any = when (op) {
            "a11y.tree" -> svc.dumpTree()
            "a11y.find" -> svc.findByText(a.optString("query"))
                ?: return reply(NO_ACTIVE_A11Y_WINDOW, true)
            "a11y.click" -> svc.clickByText(a.optString("query"))
            "a11y.scroll" -> svc.scroll(a.optBoolean("forward", true))
            "a11y.global" -> svc.globalAction(a.optString("name"))
            "a11y.portal" -> svc.openPortal(a.optString("url"))
            else -> return reply("unknown host op: $op", true)
        }
        return reply(v.toString(), false)
    }

    private fun ime(op: String, a: JSONObject): String {
        val ime = AppBotImeService.instance
            ?: return reply("{\"ok\":false,\"error\":\"AppBot IME is not the active keyboard; enable it in Settings and select it\"}", true)
        val out = if (op == "ime.type") ime.typeText(a.optString("text"), a.optBoolean("compose", false)) else ime.sendKey(a.optString("key"))
        return reply(out, out.contains("\"ok\":false"))
    }

    private fun core(op: String, a: JSONObject): String {
        val out = when (op) {
            "core.status" -> CoreHost.status(ctx).toString()
            "core.check" -> CoreHost.checkNow(ctx, a.optString("url").ifBlank { null }, a.optString("trustKey").ifBlank { null }).toString()
            else -> return reply("unknown host op: $op", true)
        }
        return reply(out, false)
    }
}
