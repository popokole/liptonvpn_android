package com.lipton.vpn.service

internal class RecoveryBudget {
    private companion object {
        const val STABLE_MS = 120_000L
        val DELAYS_MS = longArrayOf(1_000L, 3_000L, 5_000L, 10_000L, 20_000L)
    }

    private var attempts = 0
    private var lastFailureMs = 0L

    /** При каждом сбое передавайте в [nowMs] значение elapsedRealtime(). После пяти попыток возвращается null. */
    @Synchronized
    fun nextDelayMs(nowMs: Long): Long? {
        val timeMs = maxOf(lastFailureMs, nowMs)
        if (timeMs - lastFailureMs >= STABLE_MS) attempts = 0
        lastFailureMs = timeMs

        if (attempts == DELAYS_MS.size) return null
        return DELAYS_MS[attempts++]
    }

    @Synchronized
    fun reset() {
        attempts = 0
        lastFailureMs = 0L
    }
}
