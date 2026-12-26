package com.lipton.vpn.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lipton.vpn.data.model.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelRouteTest {

    private val probeHosts = listOf(
        "connectivitycheck.gstatic.com",
        "cp.cloudflare.com",
        "speed.cloudflare.com",
        "ajax.googleapis.com",
    )

    private fun rules(bypassRu: Boolean, bypassDomains: List<String> = emptyList()): List<JsonObject> {
        val server = Server(protocol = "vless", address = "edge.example", port = 443, remark = "TCP")
        val json = XrayConfigGenerator.generate(server, bypassRu = bypassRu, bypassDomains = bypassDomains)
        return JsonParser.parseString(json).asJsonObject.getAsJsonObject("routing")
            .getAsJsonArray("rules").map { it.asJsonObject }
    }

    private fun assertProbeRule(rule: JsonObject) {
        assertEquals("field", rule["type"].asString)
        assertEquals("proxy", rule["outboundTag"].asString)
        assertEquals(listOf("http"), rule.getAsJsonArray("inboundTag").map { it.asString })
        assertEquals(probeHosts.map { "full:$it" }.toSet(), rule.getAsJsonArray("domain").map { it.asString }.toSet())
    }

    @Test fun `HTTP проверки идут через прокси до исключений, для SOCKS исключения сохраняются`() {
        val excluded = probeHosts + listOf("cloudflare.com", "other.example")
        for (bypassRu in listOf(true, false)) {
            val rules = rules(bypassRu, excluded)
            assertProbeRule(rules.first())
            val custom = rules[1]
            assertEquals("direct", custom["outboundTag"].asString)
            assertFalse(custom.has("inboundTag"))
            assertEquals(excluded.map { "domain:$it" }, custom.getAsJsonArray("domain").map { it.asString })
        }
    }

    @Test fun `без пользовательских исключений проверки предшествуют geosite и geoip`() {
        val rules = rules(bypassRu = true)
        assertProbeRule(rules.first())
        assertEquals("direct", rules[1]["outboundTag"].asString)
        assertTrue(rules[1].getAsJsonArray("domain").any { it.asString == "geosite:category-ru" })
        assertEquals("direct", rules[2]["outboundTag"].asString)
        assertEquals(listOf("geoip:ru", "geoip:private"), rules[2].getAsJsonArray("ip").map { it.asString })
        assertEquals("proxy", rules.last()["outboundTag"].asString)
        assertEquals("tcp,udp", rules.last()["network"].asString)
    }
}
