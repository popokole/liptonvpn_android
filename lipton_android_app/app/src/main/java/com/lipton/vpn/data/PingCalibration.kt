package com.lipton.vpn.data

/** Показываем время установки TCP-соединения в миллисекундах без поправок. */
object PingCalibration {
    // Сохраняем публичную константу для совместимости.
    const val MAX_SHOWN_MS = Long.MAX_VALUE

    fun shown(rawMs: Long?): Long? = rawMs
}
