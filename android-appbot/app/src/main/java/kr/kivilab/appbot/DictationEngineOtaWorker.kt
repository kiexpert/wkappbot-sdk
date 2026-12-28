package kr.kivilab.appbot

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerParameters
import kr.kivilab.appbot.ui.DictationEngineOta

/**
 * Periodic WorkManager job (scheduled from MainActivity.onCreate, every 12h) that checks the
 * signed dictation-engine data channel (Rank15 bank/index + policy JSON) and switches atomically
 * when a newer verified bundle is published -- no APK reinstall. Skipped while dictation holds
 * the microphone ([AutomaticUpdatePolicy.defer]), same idle rule as the automatic APK stage.
 */
class DictationEngineOtaWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): ListenableWorker.Result {
        if (Distribution.PLAY) return ListenableWorker.Result.success()
        if (AutomaticUpdatePolicy.defer(true, McpServer.instance?.dictationCanaryPhase, false))
            return ListenableWorker.Result.success()
        DictationEngineOta.checkNow(applicationContext)
        return ListenableWorker.Result.success()
    }
}
