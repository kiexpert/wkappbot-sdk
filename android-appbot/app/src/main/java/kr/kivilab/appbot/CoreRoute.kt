package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Core-first routing (owner: "temporary code outside the core must only route to the core once the core implements it").
 * An app-side verb whose core counterpart has landed must not keep answering locally. A verb is routed to the core when the
 * core's own tools list exports it. Host-only verbs (WebView, notifications, updates, settings, window exposure policy and the
 * guarded node write) stay with the app: the core cannot apply the owner's policy for them.
 */
object CoreRoute {
    /** Verbs the app answers itself because they carry host policy; the core never shadows them. */
    private val POLICY_BOUND = setOf("a11y_windows", "a11y_window_tree", "a11y_screenshot", "a11y_inspect")

    /** Same-named verbs where the app adds the `ref` contract (stale_ref refusal, readback). The core's verb of that name has no refs:
     * routing a11y_click {ref:"0.99.99"} to it answered a bare boolean on the emulator (CI run 50475605249), losing the refusal. */
    private val APP_REF_CONTRACT = setOf("a11y_tree", "a11y_find", "a11y_click", "a11y_type", "a11y_scroll", "a11y_snapshot", "a11y_select",
        "a11y_copy", "a11y_cut", "a11y_paste", "a11y_tap", "a11y_long_press", "a11y_swipe", "a11y_wait", "a11y_scroll_to")

    /** Verb families that are plain accessibility verbs and move to the core once it exports them. */
    fun routable(name: String): Boolean = name !in POLICY_BOUND && name !in APP_REF_CONTRACT && (name.startsWith("a11y_") || name == "global_action" || name == "open_portal")

    /** True when [name] must go to the core first: it is a routable verb and the core exports it. */
    fun routeToCore(name: String, coreExports: Set<String>): Boolean = routable(name) && name in coreExports

    private fun plainCoreSchema(name: String, args: JSONObject): Boolean = when (name) {
        "a11y_tree" -> args.length() == 0
        "a11y_click", "a11y_find" -> args.length() == 1 && args.opt("query") is String
        else -> false
    }

    fun needsExports(name: String, args: JSONObject): Boolean =
        routable(name) || plainCoreSchema(name, args)

    fun permitsCoreDispatch(name: String, args: JSONObject, coreExports: Set<String>): Boolean = when {
        plainCoreSchema(name, args) -> name in coreExports
        name in POLICY_BOUND || name in APP_REF_CONTRACT -> false
        routable(name) -> routeToCore(name, coreExports)
        else -> true
    }

    /** A missing export may use the host; a lost reply after a consequential attempt may not. */
    fun <T> dispatch(name: String, args: JSONObject, coreExports: Set<String>,
                     invoke: () -> T?, ambiguous: () -> T): T? {
        if (!permitsCoreDispatch(name, args, coreExports)) return null
        return invoke() ?: if (name in setOf("global_action", "open_portal", "a11y_click")) ambiguous() else null
    }

    fun exportsOf(toolsListJson: String?): Set<String> = runCatching {
        val arr = JSONArray(toolsListJson ?: return emptySet())
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotEmpty() } }.toSet()
    }.getOrDefault(emptySet())
}
