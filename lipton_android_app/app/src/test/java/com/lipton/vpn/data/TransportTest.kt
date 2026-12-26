package com.lipton.vpn.data

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lipton.vpn.data.model.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class TransportTest {
    private val id = "00000000-0000-4000-8000-000000000001"
    private val vless = "vless://$id@edge.invalid:443?security=reality&sni=cover.invalid"

    private fun parse(uri: String) = SubscriptionParser.parseServers(uri).single()

    private fun stream(server: Server): JsonObject {
        val config = JsonParser.parseString(XrayConfigGenerator.generate(server)).asJsonObject
        val proxy = config.getAsJsonArray("outbounds").single { it.asJsonObject["tag"].asString == "proxy" }
        return proxy.asJsonObject.getAsJsonObject("streamSettings")
    }

    @Test fun `VLESS разделяет authority, SNI, Host и имя сервиса gRPC`() {
        val server = parse("$vless&type=grpc&serviceName=Api%2FStream&mode=multi" +
            "&host=host.invalid&authority=rpc.invalid%3A8443&spx=%2Fcover%3Fa%3D1%26b%3D2")
        val settings = stream(server)
        val grpc = settings.getAsJsonObject("grpcSettings")
        val reality = settings.getAsJsonObject("realitySettings")

        assertEquals("host.invalid", server.host)
        assertEquals("rpc.invalid:8443", grpc["authority"].asString)
        assertEquals("Api/Stream", grpc["serviceName"].asString)
        assertTrue(grpc["multiMode"].asBoolean)
        assertEquals("cover.invalid", reality["serverName"].asString)
        assertEquals("/cover?a=1&b=2", reality["spiderX"].asString)
    }

    @Test fun `путь и режим XHTTP не подменяют параметры Reality и gRPC`() {
        val uri = "$vless&type=xhttp&path=%2Ftransport&mode=packet-up"
        for ((suffix, expected) in listOf("" to "/", "&spx=" to "/", "&spx=%2Fcover" to "/cover")) {
            val settings = stream(parse(uri + suffix))
            val xhttp = settings.getAsJsonObject("xhttpSettings")
            assertEquals("/transport", xhttp["path"].asString)
            assertEquals("packet-up", xhttp["mode"].asString)
            assertEquals(expected, settings.getAsJsonObject("realitySettings")["spiderX"].asString)
            assertFalse(settings.has("grpcSettings"))
        }
    }

    @Test fun `Gson читает старый профиль без authority и spx`() {
        val gson = Gson()
        val server = parse("$vless&type=grpc&host=host.invalid&path=%2Ftransport&serviceName=Api")
        val saved = gson.toJsonTree(server).asJsonObject
        assertFalse(saved.has("authority"))
        assertFalse(saved.has("spx"))
        val restored = gson.fromJson(saved, Server::class.java)
        assertNull(restored.authority)
        assertNull(restored.spx)
        assertEquals(server, restored)
        val settings = stream(restored)
        val grpc = settings.getAsJsonObject("grpcSettings")
        assertFalse(grpc.has("authority"))
        assertFalse(grpc["multiMode"].asBoolean)
        assertEquals("/", settings.getAsJsonObject("realitySettings")["spiderX"].asString)
    }

    @Test fun `перестановка и смена UUID не смешивают ID разных authority, режимов и spx`() {
        val base = "$vless&type=grpc&serviceName=Api"
        val previous = listOf("", "&authority=rpc.invalid", "&mode=multi", "&spx=%2Fcover")
            .mapIndexed { i, suffix -> parse(base + suffix).copy(id = "old-$i") }
        val fresh = previous.reversed().mapIndexed { i, server -> server.copy(id = "new-$i", uuid = "rotated") }
        assertEquals(previous.reversed().map { it.id }, reuseServerIds(previous, fresh).map { it.id })
    }

    @Test fun `Trojan сохраняет имя сервиса, authority и порядок ALPN`() {
        val settings = stream(parse("trojan://test@edge.invalid:443?type=grpc&serviceName=Api%2B1" +
            "&mode=gun&authority=rpc.invalid&alpn=h2%2C%20http%2F1.1"))
        val grpc = settings.getAsJsonObject("grpcSettings")
        assertEquals("Api+1", grpc["serviceName"].asString)
        assertEquals("rpc.invalid", grpc["authority"].asString)
        assertFalse(grpc["multiMode"].asBoolean)
        val alpn = settings.getAsJsonObject("tlsSettings").getAsJsonArray("alpn")
        assertEquals(listOf("h2", "http/1.1"), alpn.map { it.asString })
    }

    @Test fun `VMess принимает параметры gRPC и ALPN только внутри ссылки`() {
        val base = mapOf(
            "add" to "edge.invalid", "id" to id, "net" to "grpc", "tls" to "tls",
            "path" to "Api", "host" to "rpc.invalid",
        )
        fun checkGrpc(fields: Map<String, Any>, serviceName: String, authority: String) {
            val json = Gson().toJson(base + fields)
            assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parseServers(json) }
            val settings = stream(parse("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray())))
            val grpc = settings.getAsJsonObject("grpcSettings")
            assertEquals(serviceName, grpc["serviceName"].asString)
            assertEquals(authority, grpc["authority"].asString)
            assertTrue(grpc["multiMode"].asBoolean)
            val alpn = settings.getAsJsonObject("tlsSettings").getAsJsonArray("alpn")
            assertEquals(listOf("h2", "http/1.1"), alpn.map { it.asString })
        }

        checkGrpc(mapOf("type" to "multi", "alpn" to "h2,http/1.1"), "Api", "rpc.invalid")
        val explicit = mapOf(
            "mode" to "multi", "serviceName" to "Other", "authority" to "other.invalid",
            "alpn" to listOf("h2", "http/1.1"),
        )
        checkGrpc(explicit, "Other", "other.invalid")
    }
}
