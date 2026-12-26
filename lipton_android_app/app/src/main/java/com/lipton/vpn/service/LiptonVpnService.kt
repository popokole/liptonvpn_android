package com.lipton.vpn.service

import com.lipton.vpn.data.defaultServer
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.lipton.vpn.MainActivity
import com.lipton.vpn.R
import com.lipton.vpn.data.SettingsManager
import com.lipton.vpn.data.SplitMode
import com.lipton.vpn.data.excludedPackages
import com.lipton.vpn.data.XrayConfigGenerator
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.widget.LiptonWidget
import com.lipton.vpn.service.LiptonNotificationHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class LiptonVpnService : VpnService() {

    companion object {
        const val ACTION_START  = "com.lipton.vpn.START"
        const val ACTION_STOP   = "com.lipton.vpn.STOP"
        const val EXTRA_SERVER_ID = "server_id"
        private const val NOTIF_CHANNEL = "lipton_vpn"
        private const val NOTIF_ID = 1
        private const val TAG = "LiptonVPN"
        // Linux delivers the child death signal when the thread that forked exits.
        // An elastic IO worker may retire even while the application is alive.
        private val nativeLauncher = java.util.concurrent.Executors.newSingleThreadExecutor { job ->
            Thread(job, "VPN native launcher").apply { isDaemon = true }
        }.asCoroutineDispatcher()

        @Volatile var vpnState: VpnStatus = VpnStatus.DISCONNECTED
            private set
        val isConnected: Boolean get() = vpnState == VpnStatus.CONNECTED

        @Volatile var currentServerRemark: String = ""
            private set

        /** Когда поднят текущий туннель (System.currentTimeMillis()); 0 — не подключено. Таймер сессии на главной. */
        @Volatile var connectedAt: Long = 0L
            private set

        /** Как часто дописывать трафик за день в DataStore. */
        private const val TRAFFIC_FLUSH_MS = 10_000L

        init { System.loadLibrary("lipton_native") }
    }

    // fork()+execv() without closing extra fds; returns [pid, readPipeFd] or null
    private external fun nativeSpawn(args: Array<String>): IntArray?
    private external fun nativeKill(pid: Int)

    inner class LocalBinder : Binder() {
        fun getService(): LiptonVpnService = this@LiptonVpnService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var vpnInterface:     ParcelFileDescriptor? = null
    private var xrayProcess:      Process?              = null
    private var tun2socksPid:     Int                   = 0
    private var tun2socksPipe:    ParcelFileDescriptor? = null
    private var splitTunnelApps:  List<String>          = emptyList()
    private var splitTunnelMode:  SplitMode             = SplitMode.ALL
    private var trafficJob:       Job?                  = null

    @Volatile var statusListener: ((VpnStatus) -> Unit)? = null
    @Volatile var logListener:    ((String)    -> Unit)? = null

    enum class VpnStatus { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING, ERROR }

    private var _status = VpnStatus.DISCONNECTED
    var status: VpnStatus
        get() = _status
        private set(v) {
            _status = v
            statusListener?.invoke(v)
        }

    @Volatile var reconnecting: Boolean = false
        private set

    var targetServerId: String? = null
        private set

    private val lifecycleMutex = Mutex()
    private var command: Job? = null
    @Volatile private var generation = 0L
    private var lastStartId = 0
    private val probe = TunnelProbe()

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val explicitStart = intent?.action == ACTION_START
        val stopping = intent?.action == ACTION_STOP
        if (!stopping && !explicitStart && command?.isActive == true && status != VpnStatus.DISCONNECTING) return START_STICKY
        val requestedId = intent?.getStringExtra(EXTRA_SERVER_ID)
        if (stopping || (explicitStart && requestedId.isNullOrBlank())) {
            stopRequested()
            return START_NOT_STICKY
        }

        val token = ++generation
        command?.cancel()
        targetServerId = requestedId
        publish(VpnStatus.CONNECTING)
        try {
            startForeground(NOTIF_ID, buildNotification("Подключение…"))
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запустить службу VPN", e)
            stopRequested()
            return START_NOT_STICKY
        }
        command = scope.launch {
            lifecycleMutex.withLock {
                if (token != generation) return@withLock
                try {
                    runConnection(requestedId, token, systemStart = !explicitStart)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    reportFailure(error)
                    Log.e(TAG, "Ошибка подключения: ${error.javaClass.simpleName}")
                    if (token == generation) publish(VpnStatus.ERROR)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { cleanupVpn() }
                    if (token == generation) finishCommand()
                }
            }
        }
        return START_STICKY
    }

    private fun reportFailure(error: Exception) {
        val message = error.message.orEmpty().take(1024)
        var topic: String? = null
        message.reader().readDiagnosticLines { if (topic == null) topic = it }
        logListener?.invoke("VPN: " + (topic ?: "error"))
    }

    private fun stopRequested() {
        getSystemService(NotificationManager::class.java).cancel(LiptonNotificationHelper.DISCONNECT_NOTIFICATION_ID)
        val token = ++generation
        command?.cancel()
        publish(VpnStatus.DISCONNECTING)
        command = scope.launch {
            lifecycleMutex.withLock {
                if (token != generation) return@withLock
                publish(VpnStatus.DISCONNECTED)
                finishCommand()
            }
        }
    }

    private fun finishCommand() {
        // Android may already have queued a newer start which has not reached us yet.
        if (lastStartId == 0 || stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        val revoked = generation
        scope.launch {
            if (generation == revoked || VpnService.prepare(this@LiptonVpnService) != null) stopRequested()
        }
    }

    // Only the latest command may publish state. The same lock owns all child
    // processes, so an old pipe EOF can never stop a new connection.
    private fun publish(next: VpnStatus, retry: Boolean = false, server: Server? = null) {
        if (next == VpnStatus.DISCONNECTED || next == VpnStatus.ERROR) targetServerId = null
        reconnecting = retry
        currentServerRemark = server?.remark.orEmpty()
        connectedAt = if (next == VpnStatus.CONNECTED) System.currentTimeMillis() else 0L
        vpnState = next
        status = next
        runCatching { notifyWidgets() }
    }

    private suspend fun runConnection(requestedId: String?, token: Long, systemStart: Boolean) {
        val settings = SettingsManager(applicationContext)
        settings.repairServerIds()
        val previousId = requestedId ?: settings.getActiveServerId()
        val initial = settings.getSubscriptions().flatMap { it.servers }
        val serverId = (initial.find { it.id == previousId }
            ?: if (requestedId == null) initial.defaultServer() else null)?.id
            ?: throw IllegalStateException("Нет выбранного сервера. Обновите подписку.")
        if (token != generation) return
        targetServerId = serverId
        val changes = Channel<Unit>(Channel.CONFLATED)
        val network = UnderlayMonitor(applicationContext) { changes.trySend(Unit) }
        val budget = RecoveryBudget()
        var hadConnection = false
        var restarting = systemStart
        try {
            network.start()
            while (currentCoroutineContext().isActive && token == generation) {
                if (!network.online()) {
                    publish(VpnStatus.CONNECTING, restarting)
                    startForeground(NOTIF_ID, buildNotification("Ожидаем сеть…"))
                    while (!network.online()) withTimeoutOrNull(5_000) { changes.receive() }
                    delay(800)
                }
                val all = settings.getSubscriptions().flatMap { it.servers }
                val server = all.find { it.id == serverId }
                    ?: throw IllegalStateException("Сервер больше не входит в подписку")
                val ended = CompletableDeferred<Unit>()
                var retry = false
                try {
                    val httpPort = withContext(Dispatchers.IO) { startAttempt(server, settings, ended) }
                    val verified = verifyStartupRoute({ network.revision.takeIf { network.online() } }) {
                        probeUntilExit(httpPort, true, ended)
                    }
                    currentCoroutineContext().ensureActive()
                    check(!ended.isCompleted && xrayProcess?.running() == true) { "VPN остановился при запуске" }
                    if (token != generation) return
                    if (!network.online() || verified != network.revision) throw RouteChanged()
                    startForeground(NOTIF_ID, buildNotification(server.remark, connected = true))
                    publish(VpnStatus.CONNECTED, server = server)
                    getSystemService(NotificationManager::class.java).cancel(LiptonNotificationHelper.DISCONNECT_NOTIFICATION_ID)
                    startTrafficLedger(settings)
                    hadConnection = true
                    restarting = true
                    watchTunnel(httpPort, network, changes, ended)
                    retry = true
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (!restarting && network.online() && error !is RouteChanged) throw error
                    reportFailure(error)
                    retry = true
                } finally {
                    if (token == generation && retry) {
                        publish(VpnStatus.CONNECTING, true)
                        startForeground(NOTIF_ID, buildNotification("Восстановление соединения…"))
                    }
                    // Retain the Android TUN descriptor while recovering. Existing
                    // routes then have no direct gap between two child processes.
                    withContext(NonCancellable + Dispatchers.IO) {
                        cleanupVpn(keepTunnel = retry && hadConnection)
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!network.online()) continue
                val delayMs = budget.nextDelayMs(SystemClock.elapsedRealtime())
                if (delayMs == null) {
                    runCatching {
                        LiptonNotificationHelper.ensureChannels(this)
                        LiptonNotificationHelper.showDisconnectNotification(this)
                    }
                    throw IllegalStateException("Сервер не отвечает после повторных попыток")
                }
                delay(delayMs)
            }
        } finally {
            network.close()
            changes.close()
        }
    }

    private suspend fun startAttempt(server: Server, settings: SettingsManager, ended: CompletableDeferred<Unit>): Int {
        val socksPort = settings.getSocksPort()
        val httpPort = settings.getHttpPort()
        splitTunnelApps = settings.getSplitTunnelApps()
        splitTunnelMode = settings.getSplitTunnelMode()
        val config = XrayConfigGenerator.generate(
            server = server, socksPort = socksPort, httpPort = httpPort,
            bypassRu = settings.getBypassRu(), bypassDomains = settings.getBypassDomains(),
            verbose = settings.getVerboseLogs(),
        )
        val binary = findXrayBinary()
        val geoDir = prepareGeoAssets(this)
        currentCoroutineContext().ensureActive()
        val pb = ProcessBuilder(binary, "run", "-config", "stdin:").redirectErrorStream(true)
        pb.environment()["XRAY_LOCATION_ASSET"] = geoDir
        val proc = pb.start()
        xrayProcess = proc
        streamLogs(proc, ended)
        // Bound pipe writes even if the child dies or never reads stdin.
        coroutineScope {
            val writer = async(Dispatchers.IO) { proc.outputStream.bufferedWriter().use { it.write(config) } }
            try {
                check(withTimeoutOrNull(8_000L) { writer.await(); true } == true) { "Xray startup timeout" }
            } finally {
                // A cancelled parent must not wait on a full pipe before killing this child.
                if (!writer.isCompleted && proc.running()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.destroyForcibly() else proc.destroy()
                }
            }
        }
        val before = SystemClock.elapsedRealtime()
        while (!ready(httpPort) || !ready(socksPort)) {
            check(proc.running() && !ended.isCompleted) { "Xray завершился при запуске" }
            check(SystemClock.elapsedRealtime() - before < 8_000L) { "Xray startup timeout" }
            delay(100)
        }
        check(proc.running() && !ended.isCompleted) { "Xray не запущен" }
        currentCoroutineContext().ensureActive()
        if (vpnInterface == null) establishTunnel()
        val tun = checkNotNull(vpnInterface) { "Не удалось создать VPN-интерфейс" }
        currentCoroutineContext().ensureActive()
        withContext(nativeLauncher) {
            tun.dup().use { startTun2Socks(it.fd, socksPort, ended) }
        }
        return httpPort
    }

    private fun ready(port: Int): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 200) }
        true
    } catch (_: java.io.IOException) { false }

    private fun Process.running(): Boolean = try {
        exitValue()
        false
    } catch (_: IllegalThreadStateException) { true }

    private suspend fun probeUntilExit(port: Int, body: Boolean, ended: CompletableDeferred<Unit>) =
        coroutineScope {
            val check = async(Dispatchers.IO) { probe.check(port, body) }
            try {
                select<Boolean> {
                    ended.onAwait { false }
                    check.onAwait { it }
                }
            } finally { check.cancel() }
        }

    private suspend fun watchTunnel(
        port: Int, network: UnderlayMonitor, changes: Channel<Unit>, ended: CompletableDeferred<Unit>,
    ) {
        var nextBody = SystemClock.elapsedRealtime() + 300_000L
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val changed = withTimeoutOrNull(if (failures == 0) 45_000L else 3_000L) {
                select<Boolean> {
                    ended.onAwait { false }
                    changes.onReceive { true }
                }
            }
            if (ended.isCompleted || !network.online()) return
            if (changed == true) {
                delay(1_200)
                changes.tryReceive()
            }
            if (ended.isCompleted || !network.online()) return
            val body = failures > 0 || changed == true || SystemClock.elapsedRealtime() >= nextBody
            val success = probeUntilExit(port, body, ended)
            if (ended.isCompleted) return
            if (success) {
                if (body) nextBody = SystemClock.elapsedRealtime() + 300_000L
                failures = 0
            } else if (++failures >= 3) return
        }
    }

    // ─── TUN interface ────────────────────────────────────────────────────────

    private fun establishTunnel() {
        vpnInterface?.close()
        vpnInterface = Builder()
            .setSession("LiptonVPN")
            .addAddress("10.10.10.1", 24)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("8.8.8.8")
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.4.4")
            .setMtu(1280)
            .also { builder ->
                // The Xray child shares our UID. Its outbound sockets must not re-enter the TUN.
                builder.addDisallowedApplication(packageName)
                // Раздельное туннелирование: в режиме «Выбранные мимо VPN» отмеченные
                // приложения идут напрямую; в режиме «Все через VPN» список не применяется.
                excludedPackages(splitTunnelMode, splitTunnelApps, packageName).forEach { pkg ->
                    try { builder.addDisallowedApplication(pkg) } catch (_: Exception) { /* приложение удалено */ }
                }
            }
            .establish()
    }

    // ─── Трафик по дням ──────────────────────────────────────────────────────
    // Весь туннель проходит через ядро xray, а оно работает в процессе приложения,
    // поэтому счётчики TrafficStats нашего uid = трафик через VPN (плюс немного
    // запросов самого приложения). Приращения раз в 10 с дописываются в DataStore.

    private fun startTrafficLedger(settings: SettingsManager) {
        trafficJob?.cancel()
        val uid = android.os.Process.myUid()
        trafficJob = scope.launch(Dispatchers.IO) {
            var lastRx = android.net.TrafficStats.getUidRxBytes(uid)
            var lastTx = android.net.TrafficStats.getUidTxBytes(uid)
            if (lastRx < 0 || lastTx < 0) return@launch   // счётчики недоступны
            suspend fun flush() {
                val rx = android.net.TrafficStats.getUidRxBytes(uid)
                val tx = android.net.TrafficStats.getUidTxBytes(uid)
                val dRx = (rx - lastRx).coerceAtLeast(0)
                val dTx = (tx - lastTx).coerceAtLeast(0)
                lastRx = rx; lastTx = tx
                try {
                    settings.addTraffic(com.lipton.vpn.data.TrafficLedger.dayKey(System.currentTimeMillis()), dRx, dTx)
                } catch (_: Exception) {}
            }
            try {
                while (isActive) {
                    delay(TRAFFIC_FLUSH_MS)
                    flush()
                }
            } finally {
                withContext(NonCancellable) { flush() }
            }
        }
    }

    private fun cleanupVpn(keepTunnel: Boolean = false) {
        trafficJob?.cancel()
        trafficJob = null
        stopTun2SocksProcess()
        if (!keepTunnel) {
            try { vpnInterface?.close() } catch (_: Exception) {}
            vpnInterface = null
        }
        xrayProcess?.let { proc ->
            runCatching {
                proc.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !proc.waitFor(750, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(750, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
        }
        xrayProcess = null
    }

    private fun stopTun2SocksProcess() {
        val pid = tun2socksPid
        if (pid > 0) {
            // SIGKILL + blocking waitpid() in native — returns only after process is fully dead
            // and the kernel has closed all its fds (including the dup'd TUN fd).
            try { nativeKill(pid) } catch (_: Exception) {}
            tun2socksPid = 0
        }
        try { tun2socksPipe?.close() } catch (_: Exception) {}
        tun2socksPipe = null
    }

    // ─── Xray helpers ─────────────────────────────────────────────────────────

    private fun findXrayBinary(): String {
        val nativeDir = applicationInfo.nativeLibraryDir
        val f = File(nativeDir, "libxray.so")
        if (f.exists()) {
            f.setExecutable(true, true)
            return f.absolutePath
        }
        throw Exception("libxray.so не найден в $nativeDir")
    }

    private fun startTun2Socks(tunFd: Int, socksPort: Int, ended: CompletableDeferred<Unit>) {
        val binary = File(applicationInfo.nativeLibraryDir, "libtun2socks.so")
        check(binary.isFile && binary.canExecute()) { "Компонент VPN недоступен для этого устройства" }
        // nativeSpawn inherits the duplicate, which the caller closes after exec.
        val result = nativeSpawn(arrayOf(
            binary.absolutePath,
            "-device", "fd://$tunFd",
            "-proxy", "socks5://127.0.0.1:$socksPort",
            "-loglevel", "warn",
        ))
        check(result != null && result.size == 2 && result[0] > 0 && result[1] >= 0) {
            "Не удалось запустить tun2socks"
        }
        tun2socksPid = result[0]
        val pipe = ParcelFileDescriptor.adoptFd(result[1])
        tun2socksPipe = pipe
        scope.launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().use { reader ->
                    reader.readDiagnosticLines { if (!ended.isCompleted) logListener?.invoke("[tun2socks] $it") }
                }
            } catch (_: java.io.IOException) {
                // Pipe closure also wakes this reader on a requested disconnect.
            } finally {
                ended.complete(Unit)
            }
        }
    }

    private fun streamLogs(proc: Process, ended: CompletableDeferred<Unit>) {
        scope.launch(Dispatchers.IO) {
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    reader.readDiagnosticLines { if (!ended.isCompleted) logListener?.invoke(it) }
                }
            } catch (_: java.io.IOException) { /* process teardown */ }
        }
        scope.launch(Dispatchers.IO) {
            try { proc.waitFor() } finally { ended.complete(Unit) }
        }
    }

    // ─── Notification ─────────────────────────────────────────────────────────

    private fun buildNotification(serverName: String, connected: Boolean = false): Notification {
        createNotifChannel()
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, LiptonVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setContentTitle(if (connected) "LiptonVPN подключён" else "LiptonVPN")
            .setOnlyAlertOnce(true)
            .setContentText(serverName.replace(Regex("[\uD83C][\uDDE6-\uDDFF][\uD83C][\uDDE6-\uDDFF]\\s*"), "").trim())
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(pendingIntent)
            .addAction(0, "Отключить", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL,
                "LiptonVPN",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Статус VPN соединения" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun notifyWidgets() {
        val manager = AppWidgetManager.getInstance(this)
        manager.getAppWidgetIds(ComponentName(this, LiptonWidget::class.java))
            .forEach { LiptonWidget.updateWidget(this, manager, it) }
        com.lipton.vpn.widget.LiptonStatusWidget.refreshAll(this)
        com.lipton.vpn.widget.LiptonServerWidget.refreshAll(this)
    }

    override fun onDestroy() {
        generation++
        scope.cancel() // The running command owns teardown, even during cancellation.
        publish(VpnStatus.DISCONNECTED)
        statusListener = null
        logListener = null
        super.onDestroy()
    }
}
