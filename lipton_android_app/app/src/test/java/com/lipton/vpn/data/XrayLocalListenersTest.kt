package com.lipton.vpn.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.lipton.vpn.data.model.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayLocalListenersTest {

    private val tcp = Server(
        id = "tcp", protocol = "vless", address = "edge.example", port = 443, remark = "TCP",
        uuid = "00000000-0000-4000-8000-000000000001", addedAt = 0L,
        network = "tcp", security = "reality", flow = "xtls-rprx-vision",
        sni = "cover.example", pbk = "A".repeat(43), sid = "0123456789abcdef", fp = "firefox",
    )

    private fun assertListeners(config: JsonObject, socksPort: Int, httpPort: Int) {
        val inbounds = config.getAsJsonArray("inbounds").map { it.asJsonObject }
        assertEquals(2, inbounds.size)
        for ((protocol, port) in mapOf("socks" to socksPort, "http" to httpPort)) {
            val inbound = inbounds.single { it["protocol"].asString == protocol }
            assertEquals(protocol, inbound["tag"].asString)
            assertEquals("127.0.0.1", inbound["listen"].asString)
            assertEquals(JsonPrimitive(port), inbound["port"])
            if (protocol == "socks") {
                val settings = inbound.getAsJsonObject("settings")
                assertTrue(settings["udp"].asBoolean)
                assertEquals("127.0.0.1", settings["ip"].asString)
            }
        }
    }

    private fun assertReality(config: JsonObject, server: Server): JsonObject {
        val proxy = config.getAsJsonArray("outbounds").single { it.asJsonObject["tag"].asString == "proxy" }.asJsonObject
        assertEquals("vless", proxy["protocol"].asString)
        val target = proxy.getAsJsonObject("settings").getAsJsonArray("vnext").single().asJsonObject
        assertEquals(server.address, target["address"].asString)
        assertEquals(server.port, target["port"].asInt)
        assertEquals(server.flow, target.getAsJsonArray("users").single().asJsonObject["flow"].asString)
        val stream = proxy.getAsJsonObject("streamSettings")
        assertEquals(server.network, stream["network"].asString)
        assertEquals("reality", stream["security"].asString)
        val reality = stream.getAsJsonObject("realitySettings")
        assertEquals(server.sni, reality["serverName"].asString)
        assertEquals(server.pbk, reality["publicKey"].asString)
        assertEquals(server.sid, reality["shortId"].asString)
        assertEquals(server.fp, reality["fingerprint"].asString)
        return stream
    }

    @Test fun `REALITY TCP сохраняет Vision и два локальных порта по умолчанию`() {
        val config = JsonParser.parseString(XrayConfigGenerator.generate(tcp)).asJsonObject
        assertListeners(config, 10808, 10809)
        val stream = assertReality(config, tcp)
        assertFalse(stream.has("grpcSettings"))
        assertFalse(stream.has("tcpSettings"))
    }

    @Test fun `REALITY gRPC сохраняет имя сервиса и только заданные локальные порты`() {
        val grpc = tcp.copy(id = "grpc", network = "grpc", serviceName = "TestApi", flow = "", port = 20809)
        val json = XrayConfigGenerator.generate(grpc, socksPort = 20808, httpPort = 20809)
        val config = JsonParser.parseString(json).asJsonObject
        assertListeners(config, 20808, 20809)
        val stream = assertReality(config, grpc)
        assertEquals(grpc.serviceName, stream.getAsJsonObject("grpcSettings")["serviceName"].asString)
        assertFalse(stream.has("tcpSettings"))
    }

    @Test fun `оба порта допускают границы диапазона`() {
        for ((socks, http) in listOf(1 to 65535, 65535 to 1)) {
            val json = XrayConfigGenerator.generate(tcp, socksPort = socks, httpPort = http)
            assertListeners(JsonParser.parseString(json).asJsonObject, socks, http)
        }
    }

    @Test fun `каждый локальный порт вне диапазона отклоняется`() {
        for (port in listOf(Int.MIN_VALUE, -1, 0, 65536, Int.MAX_VALUE)) {
            assertThrows("SOCKS $port", IllegalArgumentException::class.java) {
                XrayConfigGenerator.generate(tcp, socksPort = port)
            }
            assertThrows("HTTP $port", IllegalArgumentException::class.java) {
                XrayConfigGenerator.generate(tcp, httpPort = port)
            }
        }
    }

    @Test fun `SOCKS и HTTP не могут слушать один порт`() {
        assertThrows(IllegalArgumentException::class.java) {
            XrayConfigGenerator.generate(tcp, socksPort = 20808, httpPort = 20808)
        }
    }
}
