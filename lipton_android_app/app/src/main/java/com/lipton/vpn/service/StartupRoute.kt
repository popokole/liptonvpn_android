package com.lipton.vpn.service

internal class RouteChanged : IllegalStateException("Сеть изменилась во время подключения")

/**
 * Создание TUN само меняет маршруты. Отсчёт начинается после его запуска.
 * Пока сеть меняется, проверяем новый путь без повторного создания интерфейса.
 */
internal suspend fun verifyStartupRoute(
    route: () -> Long?,
    probe: suspend () -> Boolean,
): Long {
    repeat(2) {
        val before = route() ?: throw RouteChanged()
        val ok = probe()
        if (route() == before) {
            check(ok) { "VPN traffic timeout" }
            return before
        }
    }
    throw RouteChanged()
}
