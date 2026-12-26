package com.lipton.vpn.service

import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.data.model.UserInfo
import com.lipton.vpn.worker.ExpiryNotice
import com.lipton.vpn.worker.expiryNotice
import com.lipton.vpn.worker.trafficPercentForNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionNotificationsTest {
    private val now = 1_800_000_000L
    private val sub = Subscription(
        url = "https://example.test/sub",
        userInfo = UserInfo(download = 80, total = 100, expire = now + 1),
    )

    @Test fun `до последней секунды подписка ещё действует`() {
        val end = sub.userInfo.expire
        assertEquals(ExpiryNotice("1h", 1), sub.expiryNotice(end - 1))
        assertEquals(ExpiryNotice("1h", 1), sub.expiryNotice(end - 3599))
        assertEquals(ExpiryNotice("1h", 1), sub.expiryNotice(end - 3600))
        assertEquals(ExpiryNotice("expired", 0), sub.expiryNotice(end))
        assertEquals(ExpiryNotice("expired", 0), sub.expiryNotice(end + 1))
    }

    @Test fun `пороги не срабатывают раньше времени`() {
        val end = sub.userInfo.expire
        assertEquals(ExpiryNotice("24h", 2), sub.expiryNotice(end - 3601))
        assertEquals(ExpiryNotice("24h", 24), sub.expiryNotice(end - 24 * 3600))
        assertEquals(ExpiryNotice("3d", 25), sub.expiryNotice(end - 24 * 3600 - 1))
        assertEquals(ExpiryNotice("3d", 72), sub.expiryNotice(end - 72 * 3600))
        assertNull(sub.expiryNotice(end - 72 * 3600 - 1))
    }

    @Test fun `для пробного доступа оба уведомления отключены`() {
        val trial = sub.copy(isTrial = true)
        assertNull(trial.expiryNotice(now))
        assertNull(trial.expiryNotice(now + 2))
        assertEquals(0, trial.trafficPercentForNotice(now))
    }

    @Test fun `трафик учитывается до истечения срока и для бессрочных подписок с лимитом`() {
        assertEquals(80, sub.trafficPercentForNotice(now))
        assertEquals(0, sub.trafficPercentForNotice(now + 1))
        assertEquals(0, sub.trafficPercentForNotice(now + 2))
        val perpetual = sub.copy(userInfo = sub.userInfo.copy(expire = 0))
        assertNull(perpetual.expiryNotice(now))
        assertEquals(80, perpetual.trafficPercentForNotice(now))
        assertEquals(0, sub.copy(userInfo = sub.userInfo.copy(total = 0)).trafficPercentForNotice(now))
    }

    @Test fun `замена или продление подписки отменяет старую проверку`() {
        assertTrue(sub.copy().matchesNotificationSource(sub))
        assertFalse(sub.copy(id = "new").matchesNotificationSource(sub))
        assertFalse(sub.copy(url = "https://example.test/other").matchesNotificationSource(sub))
        assertFalse(sub.copy(lastUpdated = sub.lastUpdated + 1).matchesNotificationSource(sub))
        assertFalse(sub.copy(userInfo = sub.userInfo.copy(expire = now + 86400)).matchesNotificationSource(sub))
        assertFalse(sub.copy(userInfo = sub.userInfo.copy(download = 0)).matchesNotificationSource(sub))
        assertFalse(sub.copy(isTrial = true).matchesNotificationSource(sub))
    }

    @Test fun `очистка затрагивает только уведомления срока и трёх порогов трафика`() {
        assertEquals(setOf(1050, 1080, 1100, 2000), LiptonNotificationHelper.subscriptionNotificationIds.toSet())
    }
}
