package com.lipton.vpn.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.lipton.vpn.MainActivity
import com.lipton.vpn.R
import com.lipton.vpn.service.LiptonVpnService
import com.lipton.vpn.service.LiptonVpnService.VpnStatus

class LiptonServerWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_NEXT_SERVER = "com.lipton.vpn.WIDGET_NEXT_SERVER"

        fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val status = widgetStatus()
            val connected = status == VpnStatus.CONNECTED
            val views = RemoteViews(context.packageName, R.layout.widget_server)

            val remark = LiptonVpnService.currentServerRemark
                .replace(Regex("[\uD83C][\uDDE6-\uDDFF][\uD83C][\uDDE6-\uDDFF]\\s*"), "").trim()

            views.setTextViewText(
                R.id.wsrv_server,
                remark.ifEmpty { "Нет сервера" },
            )
            views.setTextViewText(
                R.id.wsrv_status,
                if (connected) "● ${status.widgetLabel}" else "○ ${status.widgetLabel}",
            )
            views.setTextColor(
                R.id.wsrv_status,
                if (connected) 0xFF34D058.toInt() else 0x8CB4F0C3.toInt(),
            )

            val buttonIntent = if (status.isTransitioning) {
                Intent(context, LiptonWidget::class.java).setAction(LiptonVpnService.ACTION_STOP)
            } else {
                Intent(context, LiptonServerWidget::class.java).setAction(ACTION_NEXT_SERVER)
            }
            views.setTextViewText(
                R.id.wsrv_btn_label,
                if (status.isTransitioning) status.widgetButtonLabel else "▶  Следующий",
            )
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                widgetId + 30000,
                buttonIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.wsrv_btn, pendingIntent)

            val openIntent = PendingIntent.getActivity(
                context,
                widgetId + 40000,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.wsrv_root, openIntent)

            manager.updateAppWidget(widgetId, views)
        }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, LiptonServerWidget::class.java))
            ids.forEach { updateWidget(context, manager, it) }
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { updateWidget(context, manager, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_NEXT_SERVER) return
        val status = widgetStatus()
        if (status.isTransitioning) return

        requestWidgetServer(context, status, next = true)
    }
}
