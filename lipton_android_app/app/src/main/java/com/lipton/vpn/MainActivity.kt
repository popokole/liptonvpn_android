package com.lipton.vpn

import com.lipton.vpn.data.defaultServer
import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.lipton.vpn.service.LiptonNotificationHelper
import com.lipton.vpn.service.LiptonVpnService
import com.lipton.vpn.service.LiptonVpnService.VpnStatus
import com.lipton.vpn.data.BannerLogic
import com.lipton.vpn.ui.MainScreen
import com.lipton.vpn.ui.components.ForceUpdateScreen
import com.lipton.vpn.ui.components.bannerUrl
import com.lipton.vpn.ui.auth.AuthFlow
import com.lipton.vpn.ui.auth.LoginSuccessScreen
import com.lipton.vpn.ui.auth.authStepFor
import com.lipton.vpn.ui.theme.LiptonTheme
import com.lipton.vpn.ui.theme.ThemeRevealHost
import com.lipton.vpn.ui.theme.isDark
import com.lipton.vpn.worker.ExpiryCheckWorker
import com.lipton.vpn.worker.LogCleanupWorker
import com.lipton.vpn.worker.TrafficCheckWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var skipLaunchAutoConnect = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) connectSelectedServer(askPermission = false)
    }

    // Android 13+ требует явного запроса разрешения на уведомления
    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* результат не требует обработки */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLogger.install(this)
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        // Свечение уходит под статус-бар и навигацию; цвет иконок баров выставляет LiptonTheme.
        applySystemBars()

        splash.setKeepOnScreenCondition { viewModel.state.value.loading }
        splash.setOnExitAnimationListener { view ->
            // Сплэш (Android 12+) при выходе возвращает цвета баров из темы окна — ставим свои снова.
            applySystemBars()
            val anim = ObjectAnimator.ofFloat(view.view, View.ALPHA, 1f, 0f)
            anim.duration = 380L
            anim.interpolator = DecelerateInterpolator()
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    view.remove()
                    applySystemBars()
                }
            })
            anim.start()
        }

        // Запрашиваем разрешение на уведомления (нужно для VPN foreground notification)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        viewModel.setPermissionLauncher(vpnPermissionLauncher)
        viewModel.bindService(this)
        handleLaunchIntent(intent, restored = savedInstanceState != null)

        // Schedule background workers
        LiptonNotificationHelper.ensureChannels(this)
        TrafficCheckWorker.schedule(this)
        ExpiryCheckWorker.schedule(this)
        LogCleanupWorker.schedule(this)

        // Check What's New
        viewModel.checkWhatsNew(BuildConfig.VERSION_NAME)

        // Check clipboard for subscription URL
        checkClipboard()

        setContent {
            val state by viewModel.state.collectAsState()
            var launchHandled by rememberSaveable { mutableStateOf(false) }
            LiptonTheme(appTheme = state.themeMode) {
                ThemeRevealHost(currentTheme = state.themeMode, onApply = { viewModel.setThemeMode(it) }) {
                    Box(Modifier.fillMaxSize().background(LiptonTheme.colors.bg)) {
                        // Корень: онбординг и вход → «Вы вошли» → приложение; гость — приложение без аккаунта.
                        val forceUpdate = BannerLogic.blockingUpdate(state.banners)
                        val root = when {
                            forceUpdate != null -> Root.UPDATE
                            state.loading -> Root.MAIN
                            state.isAuthed && state.loginSuccess -> Root.SUCCESS
                            state.isAuthed -> Root.MAIN
                            state.guest != null && state.authEntry == null -> Root.MAIN
                            else -> Root.AUTH
                        }
                        // Возврат на главный экран после ручного отключения не считается запуском.
                        LaunchedEffect(state.loading) {
                            if (state.loading || launchHandled) return@LaunchedEffect
                            launchHandled = true
                            if (!skipLaunchAutoConnect && root == Root.MAIN &&
                                state.autoConnectOnLaunch && state.status == VpnStatus.DISCONNECTED
                            ) {
                                connectSelectedServer(askPermission = true)
                            }
                        }
                        AnimatedContent(
                            targetState = root,
                            transitionSpec = { fadeIn(tween(320)) togetherWith fadeOut(tween(220)) },
                            label = "root",
                        ) { r ->
                            when (r) {
                                Root.AUTH -> AuthFlow(
                                    state = state,
                                    vm = viewModel,
                                    activity = this@MainActivity,
                                    start = authStepFor(state.authEntry),
                                    signupStart = state.authEntry in setOf("start", "telegram", "email"),
                                    onClose = if (state.guest != null) ({ viewModel.openAuth(null) }) else null,
                                )
                                Root.UPDATE -> forceUpdate?.let { b ->
                                    ForceUpdateScreen(
                                        b,
                                        onUpdate = {
                                            val url = bannerUrl(b) ?: return@ForceUpdateScreen
                                            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                                        },
                                        onBack = { moveTaskToBack(true) },
                                    )
                                }
                                Root.SUCCESS -> LoginSuccessScreen(state = state, onContinue = { viewModel.dismissLoginSuccess() })
                                Root.MAIN -> MainScreen(
                                    state = state,
                                    viewModel = viewModel,
                                    activity = this@MainActivity,
                                    onConnect = { connectSelectedServer(askPermission = true) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** Прозрачные бары (edge-to-edge) и цвет их иконок по текущей теме приложения. */
    private fun applySystemBars() {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = viewModel.state.value.themeMode.isDark(systemDark)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunchIntent(intent)
        checkClipboard()
    }

    private fun handleLaunchIntent(intent: Intent?, restored: Boolean = false) {
        when (intent?.action) {
            LiptonNotificationHelper.ACTION_RECONNECT -> {
                skipLaunchAutoConnect = true
                if (!restored && LiptonNotificationHelper.consumeReconnect(this, intent)) {
                    setIntent(intent)
                    connectSelectedServer(askPermission = true)
                }
            }
            "com.lipton.vpn.SHORTCUT_TOGGLE" -> {
                skipLaunchAutoConnect = true
                if (restored) return
                when (LiptonVpnService.vpnState) {
                    VpnStatus.CONNECTING, VpnStatus.CONNECTED -> viewModel.disconnect(this)
                    VpnStatus.DISCONNECTED, VpnStatus.ERROR -> connectSelectedServer(askPermission = true)
                    VpnStatus.DISCONNECTING -> Unit
                }
            }
            else -> handleDeepLink(intent)
        }
    }

    private fun connectSelectedServer(askPermission: Boolean) {
        lifecycleScope.launch {
            viewModel.state.first { !it.loading }
            lifecycle.withResumed {
                val state = viewModel.state.value
                // Устаревшее нажатие не должно выключить или перезапустить работающий VPN.
                if (state.status != VpnStatus.DISCONNECTED && state.status != VpnStatus.ERROR) return@withResumed
                val serviceStatus = LiptonVpnService.vpnState
                if (serviceStatus != VpnStatus.DISCONNECTED && serviceStatus != VpnStatus.ERROR) return@withResumed
                if (!state.isAuthed && state.guest?.ended != false) return@withResumed
                if (state.isAuthed && state.accountNoSub && state.dailyTrial == null) return@withResumed

                val servers = state.subscriptions.flatMap { it.servers }
                val server = servers.find { it.id == state.activeServerId }
                    ?: servers.defaultServer()
                    ?: return@withResumed
                val permission = VpnService.prepare(this@MainActivity)
                viewModel.clearConnectionError()
                if (permission == null) {
                    viewModel.connect(this@MainActivity, server.id)
                } else if (askPermission) {
                    vpnPermissionLauncher.launch(permission)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkClipboard()
        // Таймеры не идут, пока телефон спит: проверяем сроки пробного доступа при возврате.
        viewModel.checkTrialDeadlines()
    }

    private enum class Root { UPDATE, AUTH, SUCCESS, MAIN }

    private fun checkClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = cm.primaryClip?.getItemAt(0)?.text?.toString()
        viewModel.checkClipboard(this, text)
    }

    private fun handleDeepLink(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
        if (uri.scheme != "liptonvpn") return
        val url = when (uri.host) {
            "add" -> uri.path?.removePrefix("/") ?: return  // liptonvpn://add/https://...
            else  -> uri.toString().replaceFirst("liptonvpn://", "https://")  // legacy
        }
        if (url.isBlank()) return
        lifecycleScope.launch {
            try { viewModel.addSubscription(url) }
            catch (e: Exception) { viewModel.showError(e.message) }
        }
    }

    override fun onDestroy() {
        viewModel.unbindService(this)
        super.onDestroy()
    }
}
