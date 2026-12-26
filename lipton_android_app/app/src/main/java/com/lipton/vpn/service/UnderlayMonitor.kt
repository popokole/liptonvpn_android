package com.lipton.vpn.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.RouteInfo

internal class UnderlayMonitor(
    private val context: Context,
    private val onChange: () -> Unit,
) {
    private var listener: Listener? = null
    @Volatile private var online = true
    @Volatile var revision = 0L
        private set

    @Synchronized
    fun start() {
        if (listener != null) return
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
            val next = Listener(manager)
            // Сервис исключает свой UID из VPN, поэтому видим сеть, через которую выходит Xray.
            manager.registerDefaultNetworkCallback(next)
            listener = next
            next.seed()
        } catch (_: RuntimeException) {
            // Без доступа к состоянию сети не блокируем подключение.
            online = true
        }
    }

    fun online(): Boolean = online

    @Synchronized
    fun close() {
        val current = listener ?: return
        listener = null
        online = true
        try {
            current.manager.unregisterNetworkCallback(current)
        } catch (_: RuntimeException) {
            // Система уже могла снять регистрацию.
        }
    }

    private data class RouteSnapshot(val interfaceName: String?, val routes: Set<RouteInfo>) {
        constructor(link: LinkProperties) : this(link.interfaceName, link.routes.toSet())
    }

    private inner class Listener(val manager: ConnectivityManager) : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var path: RouteSnapshot? = null

        fun seed() {
            select(manager.activeNetwork)
            path = current?.let { manager.getLinkProperties(it) }?.let(::RouteSnapshot)
        }

        override fun onAvailable(network: Network) = update { select(network) }

        override fun onLost(network: Network) = update { current == network && select(null) }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = update {
            if (network != current) return@update false
            val previous = path
            path = RouteSnapshot(linkProperties)
            // Первые параметры новой сети относятся к тому же событию, что и onAvailable.
            previous != null && previous != path
        }

        private fun select(network: Network?): Boolean {
            online = network != null
            if (network == current) return false
            current = network
            path = null
            return true
        }

        private inline fun update(change: () -> Boolean) {
            synchronized(this@UnderlayMonitor) {
                if (listener === this && change()) {
                    revision++
                    onChange()
                }
            }
        }
    }
}
