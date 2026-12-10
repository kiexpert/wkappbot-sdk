package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import kr.kivilab.appbot.guard.LiteShellGate
import org.json.JSONObject

/** Debug instrumentation proof only; no service, activity or remote tool is exposed. */
class GuardedCoreInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val app = targetContext
            val hook = LiteShellGate.Asset { context.assets.open("wkharness-lite.sh") }
            var coreCalls = 0
            fun call(command: String, asset: LiteShellGate.Asset): Pair<String?, JSONObject?> {
                val verdict = try {
                    LiteShellGate.evaluate(app.cacheDir, asset, command, app.filesDir)
                } catch (_: Exception) {
                    "preflight unavailable"
                }
                if (verdict != null) return verdict to null
                // Only an explicitly mapped, read-only command reaches the actual hosted core.
                // The shell command line is judged by the hook, never eval'd by the main app.
                if (command != "wkappbot version") return "unsupported local core command" to null
                coreCalls++
                return null to CoreHost.callTool(app, "core_status", "{}")?.let { JSONObject(it) }
            }

            val (denial, refused) = call("git commit --no-verify -m diagnostic", hook)
            check(denial?.contains("[risk-guard] REFUSED") == true && refused == null && coreCalls == 0)
            val (missing, unavailable) = call("wkappbot version", LiteShellGate.Asset {
                context.assets.open("absent-hook.sh")
            })
            check(missing == "preflight unavailable" && unavailable == null && coreCalls == 0)
            val (unsupported, unexpected) = call("wkappbot version extra", hook)
            check(unsupported == "unsupported local core command" && unexpected == null && coreCalls == 0)

            val (error, actual) = call("wkappbot version", hook)
            check(error == null && actual != null && !actual.getBoolean("isError") && coreCalls == 1)
            val status = JSONObject(actual.getJSONArray("content").getJSONObject(0).getString("text"))
            val version = status.getString("coreVersion")
            check(version.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")))
            check(status.getString("coreOrigin") == "bundled")

            result.putString("stream", "\nPASS: real bundled QuickJS core version after shell preflight; denied, unsupported and missing hook never call core\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "\nFAIL: guarded core proof: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
