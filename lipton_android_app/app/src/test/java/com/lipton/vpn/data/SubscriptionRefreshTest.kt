package com.lipton.vpn.data

import com.google.gson.JsonObject
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.data.model.UserInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SubscriptionRefreshTest {
    private val server = Server(
        id = "a", protocol = "vless", address = "a.invalid", port = 443,
        remark = "A", sni = "sni.invalid", ping = 70L, addedAt = 1L,
    )
    private val sub = Subscription(
        id = "main", url = "https://${SUBSCRIPTION_DOMAINS.first()}/main",
        servers = listOf(server), addedAt = 2L, lastUpdated = 3L,
    )
    private val trial = sub.copy(id = "trial", url = sub.url + "-trial", isTrial = true)

    @Test fun `пинг меняет только сохранившийся профиль в актуальном списке`() {
        val removed = server.copy(id = "old")
        val added = server.copy(id = "new")
        val before = sub.copy(servers = listOf(server, removed))
        val current = sub.copy(
            name = "Новая", servers = listOf(added, server),
            lastUpdated = 4L, userInfo = UserInfo(download = 100L),
        )
        val result = listOf(trial, current).mergePings(before, mapOf("a" to 12L, "old" to 21L))
        assertEquals(listOf(trial, current.copy(servers = listOf(added, server.copy(ping = 12L)))), result)
    }

    @Test fun `пинг не переносится на другой ID или изменённый профиль и не затирает новый замер`() {
        val changes = listOf(
            server.copy(id = "b"), server.copy(address = "b.invalid"), server.copy(port = 8443),
            server.copy(protocol = "trojan"), server.copy(sni = "b.invalid"), server.copy(path = "/new"),
            server.copy(uuid = "changed"), server.copy(password = "changed"), server.copy(pbk = "changed"),
            server.copy(xhttpExtra = JsonObject().apply { addProperty("mode", "auto") }),
            server.copy(ping = 15L),
        )
        for (changed in changes) {
            val current = listOf(sub.copy(servers = listOf(changed)))
            assertEquals(current, current.mergePings(sub, mapOf("a" to 90L, "b" to 90L)))
        }
    }

    @Test fun `неудачный замер сбрасывает пинг, отсутствующий или неоднозначный пропускается`() {
        val other = server.copy(id = "b")
        val before = sub.copy(servers = listOf(server, other))
        val result = listOf(before).mergePings(before, mapOf("a" to null))
        assertEquals(listOf(server.copy(ping = null), other), result.single().servers)
        val duplicate = sub.copy(servers = listOf(server, server.copy(port = 8443)))
        assertEquals(listOf(sub), listOf(sub).mergePings(duplicate, mapOf("a" to 25L)))
    }

    @Test fun `удаление, смена ссылки и повторное добавление отменяют отложенные записи`() {
        for (current in listOf(
            emptyList<Subscription>(), listOf(trial), listOf(sub.copy(url = sub.url + "-new")),
            listOf(sub.copy(id = "new")), listOf(sub.copy(addedAt = 4L)),
        )) {
            assertEquals(current, current.mergePings(sub, mapOf("a" to 20L)))
            assertEquals(current, current.mergeRefresh(sub, emptyList(), UserInfo(total = 10L), 5L))
        }
    }

    @Test fun `обновление сохраняет ID и параллельный пинг только для прежнего профиля`() {
        val other = server.copy(id = "b", path = "/b")
        val before = sub.copy(servers = listOf(server, other))
        val measured = server.copy(ping = 25L)
        val current = before.copy(servers = listOf(measured, other))
        val fresh = listOf(
            other.copy(id = "x", uuid = "changed", addedAt = 9L, ping = null),
            server.copy(id = "y", addedAt = 9L, ping = null),
        )
        val info = UserInfo(total = 10L)
        val result = listOf(trial, current).mergeRefresh(before, fresh, info, 10L)
        val expected = listOf(other.copy(uuid = "changed", ping = null), measured)
        assertEquals(listOf(trial, current.copy(servers = expected, userInfo = info, lastUpdated = 10L)), result)
    }

    @Test fun `опоздавший ответ не затирает обновление даже в ту же миллисекунду`() {
        val current = listOf(sub).mergeRefresh(sub, sub.servers, UserInfo(total = 10L), sub.lastUpdated)
        assertEquals(sub.lastUpdated + 1, current.single().lastUpdated)
        assertEquals(current, current.mergeRefresh(sub, emptyList(), UserInfo(), 20L))
    }

    @Test fun `при переходе на новый домен пинг сохраняется без возврата старой ссылки`() {
        val legacy = sub.copy(url = "liptonvpn://${SUBSCRIPTION_DOMAINS.last()}/main")
        val fresh = server.copy(id = "fresh", ping = null)
        val updated = listOf(legacy).mergeRefresh(legacy, listOf(fresh), sub.userInfo, 9L)
        val result = updated.mergePings(legacy, mapOf("a" to 12L))
        assertEquals(sub.copy(lastUpdated = 9L, servers = listOf(server.copy(ping = 12L))), result.single())
    }

    @Test fun `замена из аккаунта или API допускает параллельный пинг, но учитывает изменения подписок`() {
        val before = listOf(trial)
        val pinged = before.mergePings(trial, mapOf("a" to 12L))
        assertEquals(listOf(sub), pinged.replaceIfUnchanged(before, sub))
        assertEquals(listOf(sub), emptyList<Subscription>().replaceIfUnchanged(emptyList(), sub))
        for (current in listOf(emptyList<Subscription>(), listOf(trial.copy(lastUpdated = 8L)), listOf(trial, sub))) {
            assertEquals(current, current.replaceIfUnchanged(before, sub))
        }
        assertEquals(before, before.replaceIfUnchanged(emptyList(), sub))
    }

    @Test fun `повторная проверка блокирует дубликат и вторую платную подписку`() {
        val current = listOf(sub)
        val alias = sub.copy(url = sub.url.replaceFirst("https://", "liptonvpn://"))
        assertThrows(Exception::class.java) { listOf(alias).baseForAddition(sub.url, isTrial = true) }
        assertThrows(Exception::class.java) { current.baseForAddition(sub.url + "-new", isTrial = false) }
        assertEquals(current, current.baseForAddition(trial.url, isTrial = true))
        assertEquals(emptyList<Subscription>(), listOf(trial).baseForAddition(sub.url, isTrial = false))
    }
}
