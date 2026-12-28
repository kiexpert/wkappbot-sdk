package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import java.io.ByteArrayInputStream
import kr.kivilab.appbot.guard.LiteShellGate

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
            val hook = LiteShellGate.Asset { app.assets.open("wkharness-lite.sh") }
            var coreCalls = 0
            fun read(command: String, asset: LiteShellGate.Asset = hook): String? =
                CoreCommandGate.read(app, command, asset) {
                    coreCalls++
                    CoreHost.callTool(app, "core_status", "{}")
                }
            fun fake(script: String) = LiteShellGate.Asset { ByteArrayInputStream(script.toByteArray()) }
            val refused = "git commit --no-verify -m diagnostic"
            check(CoreCommandGate.validate(app, refused, hook)?.contains("[risk-guard] REFUSED") == true)
            check(read(refused) == null)
            // the whole command is judged: past 2000 characters and inside a substitution (the hook's companion file)
            val filler = "echo " + "a".repeat(2100) + "; "
            for (hidden in listOf(filler + refused, "echo \$($refused)", "echo `$refused`")) {
                check(CoreCommandGate.validate(app, hidden, hook) != null) { "a hidden forbidden command was allowed" }
            }
            // and without that file nothing is judged, so nothing is allowed
            check(LiteShellGate.evaluate(app.cacheDir, hook, LiteShellGate.Asset { app.assets.open("absent-gate.sh") },
                "wkappbot version", app.filesDir) != null) { "the hook judged without its companion" }
            check(read("wkappbot version", LiteShellGate.Asset { app.assets.open("absent-hook.sh") }) == null)
            check(read("wkappbot version extra") == null)
            check(read("wkappbot version; printf ignored") == null)
            check(read("wkappbot version", fake("printf unexpected-output\\n")) == null)
            check(read("wkappbot version", fake("exit 75\\n")) == null)
            check(read("wkappbot version", fake("sleep 8\\n")) == null)
            check(coreCalls == 0) { "bad, unsupported, and timed-out hook results must not dispatch" }
            check(CoreCommandGate.cliLine(listOf("a11y", "find", "A; B"), null) == "wkappbot a11y find 'A; B'")
            check(CoreCommandGate.cliLine(listOf("sh", "pwd"), "pwd") == "pwd")
            val first = checkNotNull(read("wkappbot version"))
            val second = checkNotNull(read("wkappbot version"))
            check(first == second && coreCalls == 2)
            check(CoreCommandGate.readVersion(app) == first)
            result.putString("guardedCases", "deny, missing, unsupported, compound, malformed, nonzero, timeout, repeat, UI reader")
            result.putString("stream", "\nPASS: real bundled QuickJS core version after shell preflight; denied, unsupported and missing hook never call core\nPASS: public core gate rejects malformed, timeout and compound input with zero dispatches\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "\nFAIL: guarded core proof: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
