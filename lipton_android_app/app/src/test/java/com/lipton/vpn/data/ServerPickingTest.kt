package com.lipton.vpn.data

import com.google.gson.JsonObject
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.ServerStatus
import com.lipton.vpn.data.model.ServerStatusList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ServerPickingTest {

    @Test fun activeTunnelNeverInheritsAnotherLabel() {
        val servers = listOf(srv("de", "Германия"), srv("auto", "Авто-баланс"))
        assertNull(servers.selectedServer("removed", true))
        assertNull(servers.selectedServer(null, true))
        assertEquals("de", servers.selectedServer("de", true)?.id)
        assertEquals("auto", servers.selectedServer("removed", false)?.id)
        assertNull(emptyList<Server>().selectedServer("removed", false))
    }

    private fun srv(id: String, remark: String, address: String = "1.1.1.1", ping: Long? = null, sni: String = "a") =
        Server(id = id, protocol = "vless", address = address, port = 443, remark = remark, sni = sni, ping = ping)

    @Test fun `по умолчанию Авто-баланс, а не первый`() {
        val list = listOf(srv("de", "🇩🇪 Германия", ping = 150), srv("auto", "🇩🇪 Авто-баланс", ping = 200), srv("nl", "🇳🇱 Нидерланды", ping = 120))
        assertEquals("auto", list.defaultServer()?.id)
    }

    @Test fun `без Авто-баланса самый быстрый, без пинга первый`() {
        assertEquals("nl", listOf(srv("de", "Германия", ping = 150), srv("nl", "Нидерланды", ping = 120)).defaultServer()?.id)
        assertEquals("a", listOf(srv("a", "A"), srv("b", "B")).defaultServer()?.id)
        assertNull(emptyList<Server>().defaultServer())
    }

    @Test fun `Обход глушилок не считается Авто-балансом`() {
        val list = listOf(srv("bp", "Обход Глушилок авто"), srv("de", "Германия"))
        assertEquals("bp", list.defaultServer()?.id) // нет ни Авто-баланса, ни пинга — первый
        assertEquals("de", listOf(srv("bp", "Обход авто", ping = 300), srv("de", "Германия", ping = 100)).defaultServer()?.id)
    }

    @Test fun `название для сверки без флага и подписи`() {
        assertEquals("германия", serverTitle("🇩🇪 Германия · Франкфурт"))
        assertEquals("польша №2", serverTitle("🇵🇱 Польша №2"))
        assertEquals("германия берлин", serverTitle(" 🇩🇪 Германия Берлин"))
    }

    @Test fun `офлайн-серверы прячем, выбранный и неизвестные оставляем`() {
        val list = listOf(srv("de", "🇩🇪 Германия"), srv("pl", "🇵🇱 Польша №2"), srv("nl", "🇳🇱 Нидерланды · Амстердам"), srv("bp", "Обход Глушилок"))
        val status = ServerStatusList(servers = listOf(
            ServerStatus("Германия", status = "up"), ServerStatus("Польша №2", status = "down"),
            ServerStatus("Нидерланды", status = "down"), ServerStatus("Обход Глушилок", status = "unknown"),
        ))
        assertEquals(listOf("de", "bp"), hideOffline(list, status, null).map { it.id })
        assertEquals(listOf("de", "pl", "bp"), hideOffline(list, status, "pl").map { it.id })
        assertEquals(4, hideOffline(list, null, null).size)
        assertEquals(4, hideOffline(list, status.copy(stale = true), null).size)
        val allDown = ServerStatusList(servers = list.map { ServerStatus(serverTitle(it.remark), status = "down") })
        assertEquals(4, hideOffline(list, allDown, null).size)
    }

    @Test fun `пинг — показываем исходные миллисекунды TCP без ограничения`() {
        for (ms in listOf(null, 0L, 1L, 120L, 300L, 438L, 2_500L, Long.MAX_VALUE)) {
            assertEquals(ms, PingCalibration.shown(ms))
        }
    }

    @Test fun `пинг — разные транспорты на одном адресе измеряются отдельно`() = runBlocking {
        val tcp = srv("tcp", "Сервер")
        val grpc = tcp.copy(network = "grpc", serviceName = "api")
        val http = tcp.copy(network = "xhttp", path = "/api")
        val list = listOf(
            tcp, tcp.copy(port = 8443), tcp.copy(sni = "b"), tcp.copy(protocol = "vmess"),
            tcp.copy(security = "tls"), tcp.copy(flow = "xtls-rprx-vision"), tcp.copy(headerType = "http"),
            tcp.copy(alpn = "h2"), tcp.copy(fp = "firefox"), tcp.copy(cipher = "aes-128-gcm"),
            tcp.copy(network = "ws"), grpc, grpc.copy(serviceName = "API"),
            http, http.copy(path = "/API"), http.copy(host = "other.example"), http.copy(mode = "packet-up"),
            http.copy(path = "/a:b", serviceName = "c"), http.copy(path = "/a", serviceName = "b:c"),
        ).mapIndexed { i, server -> server.copy(id = i.toString()) }
        val out = measureServers(list, samples = 1) { 400L + it.id.toLong() }
        assertEquals(list.associate { it.id to 400L + it.id.toLong() }, out)
    }

    @Test fun `пинг — ключ не зависит от учётных данных и не раскрывает путь`() {
        val server = srv("x", "X").copy(network = "xhttp", path = "/private-route")
        val alias = server.copy(
            id = "y", remark = "Y", uuid = "other-id", password = "other-password",
            pbk = "other-key", sid = "other-short-id", ping = 75L, addedAt = 1L,
            xhttpExtra = JsonObject().apply { addProperty("token", "other-token") },
        )
        val key = endpointKey(server)
        assertEquals(key, endpointKey(alias))
        assertFalse(key.contains(server.path))
    }

    @Test fun `пинг — один адрес и транспорт меряются один раз, лучший из замеров`() = runBlocking {
        val calls = AtomicInteger()
        val seq = mutableListOf(438L, 124L, 150L)
        val list = listOf(srv("de", "Германия"), srv("fr", "Германия №3"), srv("de2", "Германия №2"))
        val out = measureServers(list) { calls.incrementAndGet(); synchronized(seq) { seq.removeAt(0) } }
        assertEquals(mapOf("de" to 124L, "fr" to 124L, "de2" to 124L), out)
        assertEquals(3, calls.get())
    }

    @Test fun `пинг — сбои пропускаются, все неудачные дают null`() = runBlocking {
        val out = measureServers(listOf(srv("x", "X"))) { throw RuntimeException("timeout") }
        assertNull(out["x"])
    }

    @Test fun `пинг — отмена замера останавливает всю очередь`() {
        val calls = AtomicInteger()
        val list = List(8) { srv("s$it", "S$it", address = "edge$it.invalid") }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                measureServers(list) {
                    calls.incrementAndGet()
                    throw CancellationException("Отмена")
                }
            }
        }
        assertEquals(1, calls.get())
    }

    @Test fun `пинг — после отмены во время синхронного замера нет повторов`() = runBlocking {
        var calls = 0
        val batch = launch {
            val parent = this
            measureServers(listOf(srv("x", "X"))) {
                calls++
                parent.cancel()
                438L
            }
        }
        batch.join()
        assertTrue(batch.isCancelled)
        assertEquals(1, calls)
    }

    @Test fun `пинг — не больше заданного числа адресов одновременно`() = runBlocking {
        val workers = mutableSetOf<Job>()
        var active = 0
        var peak = 0
        val list = (0 until 8).map { srv("s$it", "S$it", address = "10.0.0.$it") }
        measureServers(list, samples = 1, concurrency = 2) {
            workers.add(currentCoroutineContext().job)
            active++
            peak = maxOf(peak, active)
            yield()
            active--
            50L
        }
        assertEquals(2, peak)
        assertEquals(2, workers.size)
    }

    @Test fun `пинг — у параллельных проверок общий лимит и отдельные результаты`() = runBlocking {
        val list = List(8) { srv("s$it", "S$it", address = "edge$it.invalid") }
        var active = 0
        var peak = 0
        val results = List(2) { batch ->
            async {
                measureServers(list, samples = 1, concurrency = 2) {
                    active++
                    peak = maxOf(peak, active)
                    yield()
                    active--
                    438L + batch
                }
            }
        }.awaitAll()
        assertEquals(3, peak)
        results.forEachIndexed { batch, pings ->
            assertEquals(list.associate { it.id to 438L + batch }, pings)
        }
    }
}
