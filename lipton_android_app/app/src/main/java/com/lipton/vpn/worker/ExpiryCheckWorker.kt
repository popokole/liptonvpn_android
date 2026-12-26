package com.lipton.vpn.worker

import android.content.Context
import androidx.work.*
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.service.LiptonNotificationHelper
import java.util.concurrent.TimeUnit

internal data class ExpiryNotice(val threshold: String, val hoursLeft: Long)

internal fun Subscription.expiryNotice(now: Long): ExpiryNotice? {
    if (isTrial || userInfo.expire <= 0L) return null
    val seconds = userInfo.expire - now
    val threshold = when {
        seconds <= 0L         -> return ExpiryNotice("expired", 0L)
        seconds <= 3600L      -> "1h"
        seconds <= 24 * 3600L -> "24h"
        seconds <= 72 * 3600L -> "3d"
        else                  -> return null
    }
    return ExpiryNotice(threshold, (seconds + 3599L) / 3600L)
}

class ExpiryCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val generation = LiptonNotificationHelper.subscriptionGeneration
        val settings = SettingsManager(applicationContext)
        // Профиль → Приложение → «Уведомления»: выключены — молчим.
        if (!settings.getNotificationsEnabled()) return Result.success()
        LiptonNotificationHelper.ensureChannels(applicationContext)
        val now = System.currentTimeMillis() / 1000L
        for (sub in settings.getSubscriptions()) {
            val threshold = sub.expiryNotice(now)?.threshold ?: continue
            val key = "${sub.id}_expiry_$threshold"
            LiptonNotificationHelper.notifyIfCurrent(settings, generation, sub, key) { currentTime ->
                val notice = sub.expiryNotice(currentTime) ?: return@notifyIfCurrent false
                if (isStopped || notice.threshold != threshold) return@notifyIfCurrent false
                LiptonNotificationHelper.showExpiryNotification(applicationContext, sub.name, notice.hoursLeft)
                true
            }
        }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "expiry_check",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ExpiryCheckWorker>(3, TimeUnit.HOURS).build(),
            )
        }
    }
}
