package com.lipton.vpn.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.lipton.vpn.MainActivity
import com.lipton.vpn.R
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.defaultServer
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.normalizeSubscriptionUrl
import com.lipton.vpn.service.LiptonVpnService
import com.lipton.vpn.service.LiptonVpnService.VpnStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun widgetStatus(): VpnStatus = when (val status = LiptonVpnService.vpnState) {
    VpnStatus.ERROR -> VpnStatus.DISCONNECTED
    else -> status
}

internal val VpnStatus.isTransitioning: Boolean
    get() = this == VpnStatus.CONNECTING || this == VpnStatus.DISCONNECTING

internal val VpnStatus.widgetLabel: String
    get() = when (this) {
        VpnStatus.CONNECTED -> "Подключено"
        VpnStatus.CONNECTING -> "Подключение…"
        VpnStatus.DISCONNECTING -> "Отключение…"
        else -> "Отключено"
    }

internal val VpnStatus.widgetButtonLabel: String
    get() = when (this) {
        VpnStatus.CONNECTED -> "Отключить"
        VpnStatus.CONNECTING -> "Отменить"
        VpnStatus.DISCONNECTING -> "Отключение…"
        else -> "Подключить"
    }

// Android может создать новый экземпляр приёмника для каждого нажатия.
private val widgetScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
private var pendingWidgetAction: Job? = null

private suspend fun SettingsManager.widgetServers(sessionId: String?): List<Server> {
    val subs = getSubscriptions()
    // При выходе сессия может исчезнуть раньше, чем очистится список подписок.
    val available = if (sessionId != null) subs else {
        val guest = getGuestSession() ?: return emptyList()
        val url = guest.subscriptionUrl
        if (guest.expiresAt <= System.currentTimeMillis() || url.isNullOrBlank()) return emptyList()
        val target = normalizeSubscriptionUrl(url)
        subs.filter { it.isTrial && normalizeSubscriptionUrl(it.url) == target }
    }
    return available.flatMap { it.servers }.filterNot { it.id.isNullOrBlank() }
}

private suspend fun SettingsManager.widgetServerId(status: VpnStatus, next: Boolean): String? {
    val sessionId = getAuthTokens()?.sessionId
    val selected = getActiveServerId()
    val servers = widgetServers(sessionId)
    if (servers.isEmpty()) return null
    val index = servers.indexOfFirst { it.id == selected }
    if (selected != null && index < 0) return null
    val id = when {
        next -> servers[(index + 1) % servers.size].id
        selected != null -> selected
        else -> servers.defaultServer()?.id ?: return null
    }

    suspend fun stillCurrent(expected: String?): Boolean {
        val current = widgetServers(sessionId)
        if (current.none { it.id == id }) return false
        if (expected != null && expected != id && current.none { it.id == expected }) return false
        return getActiveServerId() == expected && getAuthTokens()?.sessionId == sessionId && widgetStatus() == status
    }

    if (next) {
        if (!stillCurrent(selected)) return null
        setActiveServerId(id)
    }
    if (!stillCurrent(if (next) id else selected)) return null
    return id
}

internal fun AppWidgetProvider.requestWidgetServer(context: Context, status: VpnStatus, next: Boolean) {
    pendingWidgetAction?.cancel()
    val result = goAsync()
    val app = context.applicationContext
    val job = widgetScope.launch {
        val serverId = withContext(Dispatchers.IO) {
            SettingsManager(app).widgetServerId(status, next)
        } ?: return@launch
        if (widgetStatus() != status) return@launch
        if (next && status != VpnStatus.CONNECTED) {
            LiptonServerWidget.refreshAll(app)
            return@launch
        }
        ContextCompat.startForegroundService(
            app,
            Intent(app, LiptonVpnService::class.java).apply {
                action = LiptonVpnService.ACTION_START
                putExtra(LiptonVpnService.EXTRA_SERVER_ID, serverId)
            }
        )
    }
    pendingWidgetAction = job
    job.invokeOnCompletion { result.finish() }
}

class LiptonWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE = "com.lipton.vpn.WIDGET_TOGGLE"

        fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val status = widgetStatus()
            val connected = status == VpnStatus.CONNECTED
            val views = RemoteViews(context.packageName, R.layout.widget_lipton)

            views.setTextViewText(R.id.widget_status, status.widgetLabel)
            views.setTextViewText(R.id.widget_btn_label, status.widgetButtonLabel)
            views.setInt(R.id.widget_btn, "setBackgroundColor",
                if (connected) 0xFF34D058.toInt() else 0xFFE53935.toInt())
            views.setTextColor(R.id.widget_status,
                if (connected) 0xFF34D058.toInt() else 0xFFEDFFF2.toInt())

            val remark = LiptonVpnService.currentServerRemark
                .replace(Regex("[\uD83C][\uDDE6-\uDDFF][\uD83C][\uDDE6-\uDDFF]\\s*"), "").trim()
            if (connected && remark.isNotEmpty()) {
                views.setTextViewText(R.id.widget_server, remark)
                views.setViewVisibility(R.id.widget_server, android.view.View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_server, android.view.View.GONE)
            }

            // Запоздалое нажатие «Отменить» не должно запускать VPN заново.
            val action = if (status == VpnStatus.DISCONNECTED) ACTION_TOGGLE
                else LiptonVpnService.ACTION_STOP
            val toggleIntent = PendingIntent.getBroadcast(
                context,
                widgetId,
                Intent(context, LiptonWidget::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_btn, toggleIntent)

            // Заголовок / статус — открыть приложение
            val openIntent = PendingIntent.getActivity(
                context,
                widgetId + 10000,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, openIntent)

            manager.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { updateWidget(context, manager, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_TOGGLE && intent.action != LiptonVpnService.ACTION_STOP) return

        val pending = pendingWidgetAction?.isActive == true
        pendingWidgetAction?.cancel()
        val status = widgetStatus()
        if (status == VpnStatus.DISCONNECTING) return
        if (status == VpnStatus.CONNECTING || status == VpnStatus.CONNECTED) {
            if (intent.action != LiptonVpnService.ACTION_STOP) return
            context.startService(
                Intent(context, LiptonVpnService::class.java).apply {
                    action = LiptonVpnService.ACTION_STOP
                }
            )
            return
        }
        if (pending || intent.action == LiptonVpnService.ACTION_STOP) {
            refreshAllWidgets(context)
            return
        }

        val permIntent = VpnService.prepare(context)
        if (permIntent != null) {
            // Нужно разрешение — открываем приложение
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            return
        }

        requestWidgetServer(context, status, next = false)
    }

    private fun refreshAllWidgets(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, LiptonWidget::class.java))
        ids.forEach { updateWidget(context, manager, it) }
    }
}
