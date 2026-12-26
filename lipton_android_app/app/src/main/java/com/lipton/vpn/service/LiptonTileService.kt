package com.lipton.vpn.service

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.lipton.vpn.MainActivity
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.defaultServer
import com.lipton.vpn.service.LiptonVpnService.VpnStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@RequiresApi(Build.VERSION_CODES.N)
class LiptonTileService : TileService() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var listening: Job? = null
    private var pendingStart: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            while (isActive) {
                refreshTile(LiptonVpnService.vpnState)
                delay(500)
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val context = applicationContext
        val status = LiptonVpnService.vpnState
        val pending = pendingStart?.isActive == true
        pendingStart?.cancel()

        if (status == VpnStatus.DISCONNECTING) {
            refreshTile(status)
            return
        }
        if (status == VpnStatus.CONNECTING || status == VpnStatus.CONNECTED) {
            startService(Intent(context, LiptonVpnService::class.java).apply {
                action = LiptonVpnService.ACTION_STOP
            })
            refreshTile(VpnStatus.DISCONNECTING)
            return
        }
        // Запоздалое нажатие «Отключить» не должно запускать VPN заново.
        if (pending || qsTile?.state != Tile.STATE_INACTIVE) {
            refreshTile(status)
            return
        }

        val permIntent = VpnService.prepare(context)
        if (permIntent != null) {
            val mainIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            TileServiceCompat.startActivityAndCollapse(
                this,
                PendingIntentActivityWrapper(context, 0, mainIntent, 0, /* isMutable = */ false),
            )
            return
        }

        pendingStart = scope.launch {
            val settings = SettingsManager(context)
            val selected = settings.getActiveServerId()
            val serverId = withContext(Dispatchers.IO) {
                val servers = settings.getSubscriptions().flatMap { it.servers }
                if (selected == null) servers.defaultServer()?.id
                else servers.firstOrNull { it.id == selected }?.id
            }
            if (serverId.isNullOrBlank() || settings.getActiveServerId() != selected) return@launch
            if (LiptonVpnService.vpnState != status) return@launch
            ContextCompat.startForegroundService(
                context,
                Intent(context, LiptonVpnService::class.java).apply {
                    action = LiptonVpnService.ACTION_START
                    putExtra(LiptonVpnService.EXTRA_SERVER_ID, serverId)
                }
            )
            if (listening?.isActive == true) refreshTile(VpnStatus.CONNECTING)
        }
    }

    private fun refreshTile(status: VpnStatus) {
        val tile = qsTile ?: return
        val state = when (status) {
            VpnStatus.CONNECTING, VpnStatus.CONNECTED -> Tile.STATE_ACTIVE
            VpnStatus.DISCONNECTING -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        if (tile.state == state && tile.label == "LiptonVPN") return
        tile.label = "LiptonVPN"
        tile.state = state
        tile.updateTile()
    }
}
