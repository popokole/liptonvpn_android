package com.lipton.vpn.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.lipton.vpn.MainActivity
import com.lipton.vpn.R
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.model.Subscription
import java.util.UUID

// Обновление пинга не меняет версию подписки.
internal fun Subscription.matchesNotificationSource(source: Subscription): Boolean =
    id == source.id && url == source.url && addedAt == source.addedAt && lastUpdated == source.lastUpdated &&
        !isTrial && !source.isTrial && name == source.name && userInfo == source.userInfo

object LiptonNotificationHelper {

    const val CHANNEL_TRAFFIC = "lipton_traffic"
    const val CHANNEL_EXPIRY  = "lipton_expiry"
    const val CHANNEL_SYSTEM  = "lipton_system"

    private const val TRAFFIC_ID_BASE = 1000
    private const val EXPIRY_ID = 2000
    internal val trafficThresholds = listOf(50, 80, 100)
    internal val subscriptionNotificationIds = listOf(EXPIRY_ID) + trafficThresholds.map { TRAFFIC_ID_BASE + it }

    @Volatile
    internal var subscriptionGeneration = 0L
        private set

    const val ACTION_RECONNECT = "com.lipton.vpn.RECONNECT"
    const val DISCONNECT_NOTIFICATION_ID = 3000
    private const val EXTRA_RECONNECT_ID = "com.lipton.vpn.extra.RECONNECT_ID"
    private var handledReconnectId: String? = null

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_TRAFFIC, "Трафик", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Уведомления о расходе трафика"
            },
            NotificationChannel(CHANNEL_EXPIRY, "Подписка", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Уведомления об истечении подписки"
            },
            NotificationChannel(CHANNEL_SYSTEM, "Система", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Системные уведомления LiptonVPN"
            },
        ))
    }

    private fun mainIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @Synchronized
    fun clearSubscriptionNotifications(context: Context) {
        subscriptionGeneration++
        val nm = context.getSystemService(NotificationManager::class.java)
        subscriptionNotificationIds.forEach { nm.cancel(it) }
    }

    internal suspend fun notifyIfCurrent(
        settings: SettingsManager, generation: Long, sub: Subscription, key: String,
        show: (now: Long) -> Boolean,
    ) {
        if (settings.getNotifSentFlag(key) || !settings.getNotificationsEnabled()) return
        if (settings.getSubscriptions().none { it.matchesNotificationSource(sub) }) return
        // Очистка и публикация исключают друг друга, даже если проверка началась до выхода.
        val sent = synchronized(this) {
            generation == subscriptionGeneration && show(System.currentTimeMillis() / 1000L)
        }
        if (sent) settings.setNotifSentFlag(key, true)
    }

    fun showTrafficNotification(context: Context, percent: Int, subName: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val (title, text) = when {
            percent >= 100 -> "Трафик исчерпан" to "Весь трафик подписки «$subName» использован"
            percent >= 80  -> "Трафик почти закончился" to "Использовано $percent% трафика · «$subName»"
            else           -> "Трафик 50%" to "Использовано $percent% трафика · «$subName»"
        }
        val notif = NotificationCompat.Builder(context, CHANNEL_TRAFFIC)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(mainIntent(context))
            .setAutoCancel(true)
            .build()
        nm.notify(TRAFFIC_ID_BASE + percent, notif)
    }

    fun showExpiryNotification(context: Context, subName: String, hoursLeft: Long) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val (title, text) = when {
            hoursLeft <= 0  -> "Подписка истекла" to "Подписка «$subName» истекла. Продлите для продолжения."
            hoursLeft <= 1  -> "Подписка истекает" to "Подписка «$subName» истечёт в течение часа."
            hoursLeft <= 24 -> "Подписка истекает" to "До конца подписки «$subName» не более $hoursLeft ч."
            else            -> "Подписка истекает" to "До конца подписки «$subName» не более ${(hoursLeft + 23) / 24} дн."
        }
        val notif = NotificationCompat.Builder(context, CHANNEL_EXPIRY)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(mainIntent(context))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(EXPIRY_ID, notif)
    }

    fun showDisconnectNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val reconnectId = UUID.randomUUID().toString()
        val reconnectPi = PendingIntent.getActivity(
            context, 99,
            Intent(context, MainActivity::class.java).apply {
                action = ACTION_RECONNECT
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_RECONNECT_ID, reconnectId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_SYSTEM)
            .setContentTitle("VPN отключён")
            .setContentText("Соединение прервалось. Нажмите, чтобы подключиться снова.")
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(reconnectPi)
            .addAction(0, "Подключить снова", reconnectPi)
            // Убираем сами после проверки нажатия, в том числе по кнопке.
            .addExtras(Bundle().apply { putString(EXTRA_RECONNECT_ID, reconnectId) })
            .build()
        nm.notify(DISCONNECT_NOTIFICATION_ID, notif)
    }

    fun consumeReconnect(context: Context, intent: Intent): Boolean {
        if (intent.action != ACTION_RECONNECT) return false
        val id = intent.getStringExtra(EXTRA_RECONNECT_ID) ?: return false
        intent.removeExtra(EXTRA_RECONNECT_ID)
        if (id == handledReconnectId) return false
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false

        // MainActivity экспортирована. Принимаем только нажатие по текущему уведомлению,
        // даже если Android успел выгрузить процесс после его публикации.
        val nm = context.getSystemService(NotificationManager::class.java)
        val current = nm.activeNotifications.firstOrNull { it.id == DISCONNECT_NOTIFICATION_ID }
        if (current?.notification?.extras?.getString(EXTRA_RECONNECT_ID) != id) return false
        handledReconnectId = id
        nm.cancel(DISCONNECT_NOTIFICATION_ID)
        return true
    }
}
