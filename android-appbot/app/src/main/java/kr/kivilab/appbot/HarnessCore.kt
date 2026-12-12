package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One guard decision. verdict is allow | warn | block; source is "core" (the signed JS core decided), "fallback" (the compiled stub decided). */
data class HarnessVerdict(val verdict: String, val text: String = "", val skill: String? = null, val source: String = "fallback", val coreVersion: String? = null) {
    val blocks: Boolean get() = verdict == "block"
}

/**
 * The host of the harness gate. The rules themselves live in the signed JS core (core.harness, from services/wksig/src/harness-core.js, the ONE source),
 * so a core OTA updates the gate with no APK release. This object only calls the core through CoreHost; when the core is absent, fails its signature, or
 * throws, it falls back to the compiled stub below (a port of the same stub, pinned by the same fixture) and says so: verdictSource=fallback.
 * decide() never throws, and a crash allows (only an explicit block blocks).
 */
object HarnessCore {
    fun decide(ctx: Context?, tool: String, args: JSONObject, caller: Caller, recentRows: List<JSONObject>): HarnessVerdict {
        if (ctx != null) runCatching {
            val input = JSONObject().put("tool", tool).put("args", args).put("caller", caller.json())
                .put("recentRows", JSONArray().also { a -> recentRows.takeLast(20).forEach { a.put(it) } })
            CoreHost.harness(ctx, input.toString())?.let { (json, version) ->
                val o = JSONObject(json)
                return HarnessVerdict(o.getString("verdict"), o.optString("text"), if (o.isNull("skill")) null else o.optString("skill"), "core", version)
            }
        }
        return fallback(tool, args)
    }

    // ---- the compiled fallback: a port of services/wksig/src/harness-core.js (stub-1) ----
    private val PURGEABLE = Regex("(^|/)(cache|code_cache)(/|$)|/data/app/|/data/(user/\\d+|data)/[^/]+/(cache|code_cache)(/|$)|^cacheDir(/|$)|/Android/data/[^/]+/cache(/|$)")
    private val WRITE_LIKE = Regex("(write|clone|git|save|create|mkdir|download|init|commit|checkout|push|pull|touch|copy|move|install|extract|unzip|store)", RegexOption.IGNORE_CASE)
    private val GIT_WORD = Regex("^(clone|init|git|commit|push|pull|checkout)$", RegexOption.IGNORE_CASE)
    private fun strings(v: Any?, out: MutableList<String>): MutableList<String> {
        when (v) {
            is String -> out.add(v)
            is JSONArray -> for (i in 0 until v.length()) strings(v.get(i), out)
            is JSONObject -> v.keys().forEach { strings(v.get(it), out) }
        }
        return out
    }
    fun fallback(tool: String, args: JSONObject): HarnessVerdict = runCatching {
        if (args.optBoolean("__harness_test_block", false)) return@runCatching HarnessVerdict("block", "harness-core test rule: this call is blocked.", "harness-test")
        val all = strings(args, ArrayList())
        val writeLike = WRITE_LIKE.containsMatchIn(tool) || all.any { GIT_WORD.matches(it) }
        if (writeLike && all.any { PURGEABLE.containsMatchIn(it) })
            HarnessVerdict("warn", "Repo or work files written here may be purged or replaced by Android (cacheDir, cacheDir/tmp or the install dir) and be lost. Documents, Download or any folder of your own is safer. This call is not blocked.", "storage-purgeable-path")
        else HarnessVerdict("allow")
    }.getOrDefault(HarnessVerdict("allow"))
}
