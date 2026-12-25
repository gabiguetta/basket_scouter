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
 * Twice a day: fetch the user's alerts and notify about offers that weren't there before, or
 * got cheaper. A product that is simply cheaper somewhere is no news. This replaces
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
        val today = java.time.LocalDate.now().toEpochDay()
        if (result.staleStores.any { justMissing(it.since, today) }) return Result.success()
        val (fresh, seen) = news(result.stores.flatMap { it.alerts }, settings.seenPrices(), today)
        settings.setSeenPrices(seen)
        if (fresh.isNotEmpty()) notify(fresh, result.personal)
        return Result.success()
    }

    private fun notify(fresh: List<Alert>, personal: Boolean) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(ctx)
        val n = fresh.size
        val title = if (personal) {
            if (n == 1) "מבצע חדש על מוצר שאתם קונים" else "$n מבצעים חדשים על מוצרים שאתם קונים"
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
        private const val FORGET_DAYS = 14

        /** A store's prices stopped arriving in the last few days: others look cheapest only because of
         *  that, so wait. One missing for longer has left the comparison; the rest still deserve alerts. */
        internal fun justMissing(since: String?, today: Long): Boolean {
            val day = runCatching { java.time.LocalDate.parse(since!!.take(10)).toEpochDay() }.getOrNull() ?: return false
            return today - day <= WAIT_DAYS
        }

        private const val WAIT_DAYS = 7

        /** The offers to announce, and what to remember: each product's last price at each store as
         *  "chain:store:product|price|day". [seen] null: the first check, which only takes note. An offer
         *  that was gone for two weeks is news again. */
        internal fun news(alerts: List<Alert>, seen: Set<String>?, today: Long): Pair<List<Alert>, Set<String>> {
            val last = seen.orEmpty().mapNotNull { e ->
                val p = e.split("|")
                val price = p.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
                val day = p.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
                if (today - day > FORGET_DAYS) null else p[0] to (price to day)
            }.toMap()
            fun key(a: Alert) = "${a.chain}:${a.storeId}:${a.product ?: a.itemCode}"
            val fresh = if (seen == null) emptyList() else alerts.filter { a ->
                a.offer != null && (last[key(a)]?.let { a.effectivePrice < it.first - 0.005 } ?: true)
            }
            val now = last + alerts.associate { key(it) to (it.effectivePrice to today) }
            return fresh.sortedByDescending { it.saving } to now.map { (k, v) -> "$k|${v.first}|${v.second}" }.toSet()
        }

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
