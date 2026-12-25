package com.salesfinder.app.alerts

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.salesfinder.app.BuildConfig
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.ShoppingStore
import java.util.concurrent.TimeUnit

/**
 * Keeps the phone's copy of the shopping list in step while the app is closed: sends changes made
 * without a connection once it returns, and fetches the other phone's now and then, so the copy is
 * recent when the list is opened in a store with no reception.
 */
class ListSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = ShoppingStore.get(applicationContext, Api(BuildConfig.SERVER, Settings(applicationContext).deviceId()))
        val ok = store.sync(background = true)
        return if (!ok && store.waiting > 0) Result.retry() else Result.success()
    }

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Changes are waiting: try as soon as there's a network, then every few minutes. */
        fun retry(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "list-send", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ListSyncWorker>().setConstraints(online)
                    .setInitialDelay(30, TimeUnit.SECONDS)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES).build(),
            )
        }

        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "list-refresh", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ListSyncWorker>(30, TimeUnit.MINUTES).setConstraints(online).build(),
            )
        }
    }
}
