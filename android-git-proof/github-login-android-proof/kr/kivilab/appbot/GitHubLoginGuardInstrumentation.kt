package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.os.Bundle
import kr.kivilab.appbot.guard.LiteShellGate
import java.util.concurrent.atomic.AtomicInteger

/** Disposable-emulator proof of the real Android preflight and non-semantic code display. */
class GitHubLoginGuardInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val ctx = targetContext
            val manager = ctx.getSystemService(NotificationManager::class.java)
            val before = manager.activeNotifications.map { it.id }.toSet()
            val line = CoreCommandGate.cliLine(listOf("git", "login"), null)
            check(line == "wkappbot git login")
            val refusal = CoreCommandGate.validate(ctx, line, LiteShellGate.Asset {
                "printf '%s' 'Synthetic harness refusal'; exit 2\n".byteInputStream()
            })
            check(refusal == "Synthetic harness refusal") { "The real Android preflight did not run the deny fixture." }
            val possiblePrompt = AtomicInteger()
            val denied = OwnerGitCliDispatch.afterHarness(refusal, onRefused = { "refused" }) {
                possiblePrompt.incrementAndGet()
                GitHubOwnerPrompt.notifyOwner(ctx)
                "unexpected notification"
            }
            check(denied == "refused" && possiblePrompt.get() == 0)
            check(manager.activeNotifications.map { it.id }.toSet() == before) { "Denied command changed notifications." }

            val failures = AtomicInteger()
            runOnMainSync {
                val syntheticCode = "AB12-CD34"
                val view = GitHubVerificationCodeView(ctx, android.graphics.Color.BLACK)
                view.setCode(syntheticCode)
                val node = view.createAccessibilityNodeInfo()
                val semanticallyVisible = listOf(node.text, node.contentDescription, node.hintText)
                    .any { it?.contains(syntheticCode) == true }
                if (semanticallyVisible || view.accessibilityNodeProvider != null || view.isSaveEnabled)
                    failures.incrementAndGet()
            }
            check(failures.get() == 0) { "The verification code is present in semantic or saved view state." }
            report.putString("stream", "\nPASS: Android harness denial made zero owner UI/notification calls; verification code absent from Android accessibility node\n")
            finish(Activity.RESULT_OK, report)
        } catch (e: Throwable) {
            report.putString("stream", "\nFAIL: GitHub login proof: ${e.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, report)
        }
    }
}
