package com.lipton.vpn.data

import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.Subscription
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProfileRefreshCombinationTest {

    private val tcp = Server(
        id = "tcp", protocol = "vless", address = "edge.invalid", port = 443,
        remark = "Германия", uuid = "old", security = "tls", addedAt = 1L,
    )

    private fun withAlias(server: Server) = listOf(
        server, server.copy(id = "${server.id}-alt", remark = "${server.remark} · Резерв"),
    )

    @Test fun `13 профилей делят 7 замеров и сохраняют свои ID при перестановке до завершения пинга`() = runBlocking {
        val groups = listOf(
            withAlias(tcp),
            withAlias(tcp.copy(id = "grpc", network = "grpc", serviceName = "api")),
            withAlias(tcp.copy(id = "ws", network = "ws", path = "/ws")),
            withAlias(tcp.copy(id = "http", network = "xhttp", path = "/stream")),
            withAlias(tcp.copy(id = "pl", address = "pl.invalid", remark = "Польша")),
            withAlias(tcp.copy(id = "nl", address = "nl.invalid", remark = "Нидерланды")),
            listOf(tcp.copy(id = "fi", address = "fi.invalid", remark = "Финляндия")),
        )
        val before = Subscription(
            id = "main", url = "https://sub.invalid/main", servers = groups.flatten(),
            addedAt = 2L, lastUpdated = 3L,
        )
        val expectedPings = groups.flatMapIndexed { i, group -> group.map { it.id to 20L + i } }.toMap()
        val calls = AtomicInteger()
        val delayed = measureServers(before.servers, samples = 1) {
            calls.incrementAndGet()
            expectedPings.getValue(it.id)
        }
        assertEquals(7, calls.get())
        assertEquals(13, delayed.size)
        assertEquals(expectedPings, delayed)

        val reordered = before.servers.reversed().map {
            if (it.id == "grpc-alt") it.copy(uuid = "rotated") else it
        }
        val fresh = reordered.mapIndexed { i, server -> server.copy(id = "new-$i", addedAt = 4L) }
        val refreshed = listOf(before).mergeRefresh(before, fresh, before.userInfo, 5L)
        assertEquals(reordered, refreshed.single().servers)

        val current = refreshed.mergePings(refreshed.single(), mapOf("tcp-alt" to 8L))
        val result = current.mergePings(before, delayed)
        val expected = reordered.map { server ->
            when (server.id) {
                "grpc-alt" -> server
                "tcp-alt" -> server.copy(ping = 8L)
                else -> server.copy(ping = expectedPings.getValue(server.id))
            }
        }
        assertEquals(expected, result.single().servers)
    }
}
