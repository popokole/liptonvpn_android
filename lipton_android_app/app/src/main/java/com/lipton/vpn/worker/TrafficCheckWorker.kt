package com.lipton.vpn.worker

import android.content.Context
import androidx.work.*
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.data.model.usedPercent
import com.lipton.vpn.service.LiptonNotificationHelper
import java.util.concurrent.TimeUnit

internal fun Subscription.trafficPercentForNotice(now: Long): Int {
    if (isTrial || userInfo.total <= 0L) return 0
    if (userInfo.expire != 0L && userInfo.expire <= now) return 0
    return (userInfo.usedPercent() * 100).toInt()
}

class TrafficCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val generation = LiptonNotificationHelper.subscriptionGeneration
        val settings = SettingsManager(applicationContext)
        // Профиль → Приложение → «Уведомления»: выключены — молчим.
        if (!settings.getNotificationsEnabled()) return Result.success()
        LiptonNotificationHelper.ensureChannels(applicationContext)
        val now = System.currentTimeMillis() / 1000L
        for (sub in settings.getSubscriptions()) {
            val percent = sub.trafficPercentForNotice(now)
            for (threshold in LiptonNotificationHelper.trafficThresholds) {
                if (percent < threshold) continue
                val key = "${sub.id}_traffic_$threshold"
                LiptonNotificationHelper.notifyIfCurrent(settings, generation, sub, key) { currentTime ->
                    if (isStopped || sub.trafficPercentForNotice(currentTime) < threshold) return@notifyIfCurrent false
                    LiptonNotificationHelper.showTrafficNotification(applicationContext, threshold, sub.name)
                    true
                }
            }
        }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "traffic_check",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<TrafficCheckWorker>(6, TimeUnit.HOURS).build(),
            )
        }
    }
}
