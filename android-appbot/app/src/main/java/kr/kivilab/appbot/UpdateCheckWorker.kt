package kr.kivilab.appbot

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Daily WorkManager job (scheduled from MainActivity.onCreate); runs UpdateManager's own check.
 * Return type spelled out as ListenableWorker.Result, not the bare "Result" Worker.doWork() itself
 * uses -- Kotlin's own kotlin.Result is in scope by default and would otherwise shadow it.
 */
class UpdateCheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): ListenableWorker.Result {
        UpdateManager.performCheck(applicationContext)
        return ListenableWorker.Result.success()
    }
}
