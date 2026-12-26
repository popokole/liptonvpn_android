package com.lipton.vpn.data

import com.lipton.vpn.data.model.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileIdentityTest {

    private val tcp = Server(
        id = "tcp", protocol = "vless", address = "edge.example", port = 443,
        remark = "Германия · Берлин", uuid = "old", security = "reality",
        sni = "one.example", pbk = "key", sid = "short", addedAt = 10L,
    )

    @Test fun `13 строк на одном адресе сохраняют свои ID и даты после перестановки`() {
        val grpc = tcp.copy(network = "grpc")
        val http = tcp.copy(network = "xhttp")
        val previous = listOf(
            tcp, tcp.copy(sni = "two.example"), tcp.copy(remark = "Германия · Франкфурт"),
            tcp.copy(remark = "Авто-баланс"), tcp.copy(headerType = "http"),
            grpc, grpc.copy(serviceName = "api"), grpc.copy(serviceName = "API"),
            http, http.copy(path = "/api"), http.copy(path = "/API"),
            http.copy(host = "other.example"), http.copy(mode = "packet-up"),
        ).mapIndexed { i, row -> row.copy(id = "old-$i", addedAt = i + 1L, ping = 70L) }
        val reordered = previous.reversed()
        val fresh = reordered.mapIndexed { i, row ->
            row.copy(id = "new-$i", addedAt = 100L, ping = null, uuid = "rotated")
        }

        val result = reuseServerIds(previous, fresh)

        assertEquals(13, result.map { it.id }.distinct().size)
        assertEquals(reordered.map { it.copy(uuid = "rotated", ping = null) }, result)
    }

    @Test fun `после перестановки псевдонимов общий ID остаётся у первого владельца из кэша`() {
        val alias = tcp.copy(remark = "Авто-баланс", addedAt = 20L)
        val grpc = tcp.copy(network = "grpc", addedAt = 30L)
        val previous = listOf(tcp, alias, grpc)
        val fresh = listOf(alias, grpc, tcp).mapIndexed { i, row -> row.copy(id = "new-$i", addedAt = 100L) }

        val repaired = reuseServerIds(previous, fresh)

        assertEquals(listOf(alias.copy(id = "new-0"), grpc.copy(id = "new-1"), tcp), repaired)
        assertEquals(repaired.reversed(), reuseServerIds(repaired, fresh.reversed()))
    }

    @Test fun `чужой ID не переходит псевдониму при исчезновении владельца`() {
        val alias = tcp.copy(remark = "Авто-баланс")
        val result = reuseServerIds(listOf(tcp, alias), listOf(alias))

        assertTrue(result.single().id.isNotBlank())
        assertTrue(result.single().id != tcp.id)
    }

    @Test fun `новые строки с конфликтующими ID не перехватывают старый выбор`() {
        val fresh = listOf(
            tcp.copy(remark = "Новый"), tcp.copy(id = "same", path = "/1"),
            tcp.copy(id = "same", path = "/2"), tcp.copy(id = " ", path = "/3"),
            tcp.copy(id = "fresh", addedAt = 100L),
        )
        val result = reuseServerIds(listOf(tcp), fresh)

        assertEquals(fresh.size, result.map { it.id }.distinct().size)
        assertTrue(result.all { it.id.isNotBlank() })
        assertEquals("same", result[1].id)
        assertEquals(tcp, result.last())
    }

    @Test fun `смена ключей не отнимает ID точного совпадения ниже в списке`() {
        val second = tcp.copy(id = "second", uuid = "second", addedAt = 20L)
        val rotated = second.copy(id = "new", uuid = "rotated", pbk = "new-key", sid = "new-short", addedAt = 100L)
        val fresh = listOf(rotated, tcp.copy(id = "fresh"))

        val result = reuseServerIds(listOf(tcp, second), fresh)

        assertEquals(listOf(rotated.copy(id = second.id, addedAt = second.addedAt), tcp), result)
    }

    @Test fun `при смене ключей Reality одинаковые профили различаются по оставшимся UUID`() {
        val second = tcp.copy(id = "second", uuid = "second", addedAt = 20L)
        val reordered = listOf(second, tcp).map { it.copy(pbk = "rotated", sid = "new-short") }
        val fresh = reordered.mapIndexed { i, row -> row.copy(id = "new-$i", addedAt = 100L) }

        assertEquals(reordered, reuseServerIds(listOf(tcp, second), fresh))
    }

    @Test fun `полностью одинаковые строки при смене пароля расходуются по одной`() {
        val first = tcp.copy(protocol = "trojan", security = "tls", uuid = "", password = "old", pbk = "", sid = "")
        val second = first.copy(id = "second", addedAt = 20L)
        val fresh = first.copy(id = "new", addedAt = 100L, password = "rotated")

        val result = reuseServerIds(listOf(first, second), listOf(fresh, fresh, fresh))

        assertEquals(listOf(first.copy(password = "rotated"), second.copy(password = "rotated"), fresh), result)
    }
}
