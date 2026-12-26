package com.lipton.vpn.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecoveryBudgetTest {
    private val budget = RecoveryBudget()

    @Test fun `при частых сбоях доступны только пять попыток с растущей задержкой`() {
        assertEquals(
            listOf(1_000L, 3_000L, 5_000L, 10_000L, 20_000L),
            List(5) { budget.nextDelayMs(0L) },
        )
        repeat(10) { assertNull(budget.nextDelayMs(0L)) }
    }

    @Test fun `для сброса нужны две минуты подряд без сбоев`() {
        assertEquals(1_000L, budget.nextDelayMs(0L))
        assertEquals(3_000L, budget.nextDelayMs(119_999L))
        assertEquals(5_000L, budget.nextDelayMs(120_000L))
        assertEquals(1_000L, budget.nextDelayMs(240_000L))
        assertEquals(3_000L, budget.nextDelayMs(240_001L))
    }

    @Test fun `после исчерпания лимита каждый новый сбой прерывает период стабильности`() {
        repeat(5) { budget.nextDelayMs(0L) }
        assertNull(budget.nextDelayMs(119_999L))
        assertNull(budget.nextDelayMs(120_000L))
        assertEquals(1_000L, budget.nextDelayMs(240_001L))
    }

    @Test fun `откат времени не приближает сброс`() {
        assertEquals(1_000L, budget.nextDelayMs(200_000L))
        assertEquals(3_000L, budget.nextDelayMs(0L))
        assertEquals(5_000L, budget.nextDelayMs(319_999L))
    }

    @Test fun `ручной сброс сразу возвращает все попытки и очищает время последнего сбоя`() {
        repeat(5) { budget.nextDelayMs(500_000L) }
        assertNull(budget.nextDelayMs(500_000L))
        budget.reset()
        assertEquals(
            listOf(1_000L, 3_000L, 5_000L, 10_000L, 20_000L, null),
            List(6) { budget.nextDelayMs(0L) },
        )
        assertEquals(1_000L, budget.nextDelayMs(120_000L))
    }
}
