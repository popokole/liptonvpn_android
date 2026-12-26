package com.lipton.vpn.data

import com.lipton.vpn.data.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtocolVariantTest {
    private val oldUuid = "00000000-0000-4000-8000-000000000001"
    private val newUuid = "00000000-0000-4000-8000-000000000002"

    private fun assertStableIds(vararg variants: String) {
        fun parse(uuid: String, rows: List<String>) = SubscriptionParser.parseServers(
            rows.joinToString("\n") { "vless://$uuid@edge.invalid:443?type=grpc&mode=multi&$it" },
        )

        val previous = parse(oldUuid, variants.toList()).mapIndexed { i, server ->
            server.copy(id = "old-$i", addedAt = 10L + i)
        }
        val fresh = parse(newUuid, variants.reversed())
        val expected = previous.reversed().map { it.copy(uuid = newUuid) }

        assertEquals(variants.size, previous.size)
        assertEquals(expected, reuseServerIds(previous, fresh))
    }

    @Test fun `gRPC различает путь и имя сервиса при одинаковом режиме`() {
        val tls = "security=tls&sni=cover.invalid"
        assertStableIds(
            "$tls&path=%2FRpc&serviceName=Api%2FStream",
            "$tls&path=%2Frpc&serviceName=Api%2FStream",
            "$tls&path=%2FRpc&serviceName=Api%2Fstream",
        )
    }

    @Test fun `одинаковый authority не объединяет разные имена TLS`() {
        val grpc = "security=tls&serviceName=Api&authority=rpc.invalid"
        assertStableIds("$grpc&sni=one.invalid", "$grpc&sni=two.invalid")
    }

    @Test fun `при смене UUID варианты Reality сохраняют ID по каждому параметру`() {
        val base = "security=reality&sni=cover.invalid&serviceName=Api"
        assertStableIds(
            "$base&pbk=keyA&sid=01&spx=%2FA&fp=chrome",
            "$base&pbk=keyB&sid=01&spx=%2FA&fp=chrome",
            "$base&pbk=keyA&sid=02&spx=%2FA&fp=chrome",
            "$base&pbk=keyA&sid=01&spx=%2Fa&fp=chrome",
            "$base&pbk=keyA&sid=01&spx=%2FA&fp=firefox",
        )
    }

    @Test fun `псевдонимы с общим названием сохраняют свои ID после смены UUID`() {
        val grpc = "security=tls&serviceName=Api&sni=cover.invalid"
        assertStableIds("$grpc#Германия · Дом", "$grpc#Германия · Работа")
    }

    @Test fun `смена только пароля Trojan сохраняет ID и сбрасывает пинг только у изменённой строки`() {
        fun parse(first: String, second: String) = SubscriptionParser.parseServers(
            listOf(first, second).joinToString("\n") {
                "trojan://$it@edge.invalid:443?type=grpc&mode=multi&serviceName=Api#Берлин"
            },
        )

        val (kept, changed) = parse("first", "second").mapIndexed { i, server ->
            server.copy(id = "old-$i", addedAt = 10L + i, ping = 20L + i)
        }
        val before = Subscription(url = "https://sub.invalid/main", servers = listOf(kept, changed))
        val fresh = parse("rotated", "first")
        val result = listOf(before).mergeRefresh(before, fresh, before.userInfo, before.lastUpdated + 1)

        assertEquals(listOf(changed.copy(password = "rotated", ping = null), kept), result.single().servers)
    }
}
