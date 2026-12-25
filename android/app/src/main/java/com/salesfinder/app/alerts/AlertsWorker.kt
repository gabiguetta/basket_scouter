package com.salesfinder.app.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.salesfinder.app.BuildConfig
import com.salesfinder.app.MainActivity
import com.salesfinder.app.R
import com.salesfinder.app.data.Alert
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.Settings
import com.salesfinder.app.ui.shekel
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Twice a day: fetch the user's alerts and notify about new ones (a product
 * newly cheaper at one of their stores, or a new price for it). This replaces
 * location triggers (product decision): no background location.
 */
class AlertsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        if (!settings.notifyAlerts.first()) return Result.success()
        val result = try {
            Api(BuildConfig.SERVER, settings.deviceId()).alerts(settings.favorites.first())
        } catch (e: IOException) {
            return Result.retry()   // server unreachable (PC off, Tailscale disconnected): try later
        }
        val current = result.stores.flatMap { s -> s.alerts.map { a -> key(a) to a } }.toMap()
        val seen = settings.seenAlerts()
        val fresh = current.filterKeys { it !in seen }.values.sortedByDescending { it.saving }
        settings.setSeenAlerts(current.keys)
        if (fresh.isNotEmpty()) notify(fresh, result.personal)
        return Result.success()
    }

    private fun key(a: Alert) = "${a.chain}:${a.storeId}:${a.product ?: a.itemCode}:${a.effectivePrice}"

    private fun notify(fresh: List<Alert>, personal: Boolean) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(ctx)
        val n = fresh.size
        val title = if (personal) {
            if (n == 1) "מוצר שאתם קונים זול יותר עכשיו" else "$n מוצרים שאתם קונים זולים יותר עכשיו"
        } else {
            if (n == 1) "מבצע חדש על מוצר יסוד" else "$n מבצעים חדשים על מוצרי יסוד"
        }
        val lines = fresh.take(5).map { line(it) }
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(lines.first())
            .setStyle(NotificationCompat.InboxStyle().also { s -> lines.forEach { s.addLine(it) } }
                .setSummaryText(if (n > lines.size) "ועוד ${n - lines.size}" else null))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, notification)
    }

    private fun line(a: Alert): String {
        val name = a.name ?: a.yourName ?: a.itemCode
        val perKg = if (a.isWeighted) " לק\"ג" else ""
        val than = com.salesfinder.app.ui.cheaperThan(a)?.let { " · $it" } ?: ""
        return "$name ${shekel(a.effectivePrice)}$perKg ב${com.salesfinder.app.ui.shortName(a.store ?: a.chain)}$than"
    }

    companion object {
        private const val CHANNEL = "deals"
        private const val NOTIFICATION_ID = 1
        private const val WORK = "alerts"

        private fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "מבצעים על המוצרים שלי", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }

        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Check twice a day while enabled; [now] also checks right away. */
        fun schedule(ctx: Context, now: Boolean = false) {
            val wm = WorkManager.getInstance(ctx)
            wm.enqueueUniquePeriodicWork(
                WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<AlertsWorker>(12, TimeUnit.HOURS).setConstraints(online).build(),
            )
            if (now) wm.enqueue(OneTimeWorkRequestBuilder<AlertsWorker>().setConstraints(online).build())
        }

        fun cancel(ctx: Context) = WorkManager.getInstance(ctx).cancelUniqueWork(WORK)
    }
}
