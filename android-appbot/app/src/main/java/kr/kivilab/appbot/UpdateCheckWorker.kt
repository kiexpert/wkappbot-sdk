package kr.kivilab.appbot

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Daily check and unique idle retry. Android still owns the final installation confirmation. */
class UpdateCheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): ListenableWorker.Result =
        if (UpdateManager.performCheck(applicationContext)) ListenableWorker.Result.retry()
        else ListenableWorker.Result.success()

    companion object {
        internal fun retryWhenIdle(ctx: Context) {
            val request = OneTimeWorkRequestBuilder<UpdateCheckWorker>()
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("appbot-update-idle-retry", ExistingWorkPolicy.KEEP, request)
        }
    }
}
