package kr.kivilab.appbot

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Periodic WorkManager job (scheduled from MainActivity.onCreate, every 6h) that checks the signed
 * core update channel (CoreHost.DEFAULT_UPDATE_URL) and switches atomically when a newer, verified
 * core is published -- same mechanism and trust rules as the on-demand core_check MCP tool
 * (CoreHost.checkNow), just on a timer instead of waiting for an AI to ask.
 */
class CoreUpdateCheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): ListenableWorker.Result {
        if (CoreHost.automaticCheckEnabled(applicationContext)) CoreHost.checkNow(applicationContext, null, null)
        return ListenableWorker.Result.success()
    }
}
