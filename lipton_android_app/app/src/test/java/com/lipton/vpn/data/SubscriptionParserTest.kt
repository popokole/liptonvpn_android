package com.lipton.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class SubscriptionParserTest {
    private val id = "e74922db-89e2-459b-9a52-130fad880667"
    private val vless = "vless://$id@edge.invalid:443"

    private fun encoded(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun vmess(json: String) = "vmess://" + encoded(json)

    private fun reject(body: String, contentType: String? = null) {
        assertThrows(body, IllegalArgumentException::class.java) {
            SubscriptionParser.parseServers(body, contentType)
        }
    }

    @Test fun `пустой ответ и отсутствующий или испорченный адрес отклоняются`() {
        reject("  \r\n")
        reject("vless://$id@:443")
        reject("trojan://pass@:443")
        reject(vmess("""{"id":"$id","port":443}"""))
        for (address in listOf("", "   ", "a b", "edge.invalid:443", "https://edge.invalid")) {
            reject(vmess("""{"add":"$address","id":"$id","port":443}"""))
        }
    }

    @Test fun `VLESS и VMess требуют полноценный UUID`() {
        reject("vless://edge.invalid:443")
        reject(vmess("""{"add":"edge.invalid","port":443}"""))
        for (bad in listOf("", "not-a-uuid", "1-2-3-4-5", id.dropLast(1) + "z")) {
            reject("vless://$bad@edge.invalid:443")
            reject(vmess("""{"add":"edge.invalid","id":"$bad","port":443}"""))
        }
        reject(vmess("""{"add":"edge.invalid","id":["$id"],"port":443}"""))
    }

    @Test fun `Trojan отклоняет отсутствующий пароль, пробелы и управляющие символы`() {
        reject("trojan://edge.invalid:443")
        for (password in listOf("", "%20%20", "%09", "abc%00def", "abc%0D%0A", "%FF")) {
            reject("trojan://$password@edge.invalid:443")
        }
    }

    @Test fun `некорректный явный порт не заменяется на 443`() {
        for (port in listOf("", "0", "-1", "+443", "443.0", "abc", "65536", "999999999999")) {
            reject("vless://$id@edge.invalid:$port?type=tcp")
            reject("trojan://pass@[2001:db8::1]:$port#Тест")
            reject(vmess("""{"add":"edge.invalid","id":"$id","port":"$port"}"""))
        }
        for (port in listOf("0", "65536", "443.0", "null", "true", "[443]")) {
            reject(vmess("""{"add":"edge.invalid","id":"$id","port":$port}"""))
        }
    }

    @Test fun `HTML со ссылкой отклоняется до и после декодирования`() {
        val html = "\uFEFF<!DOCTYPE html>\n<HTML><pre>\n$vless\n</pre></HTML>"
        reject(html, "text/plain")
        reject(encoded(html))
        reject("<div>\n$vless\n</div>")
        reject("$vless#Сервер</pre>")
        reject(vless, "Text/HTML; charset=UTF-8")
        reject(encoded(vless), "application/xhtml+xml")
    }

    @Test fun `ошибка в одной из поддерживаемых ссылок исключает частичное обновление`() {
        reject("$vless\ntrojan://@edge.invalid:443")
        reject(encoded("vmess://!\n$vless"))
    }

    @Test fun `обычный список и многострочный Base64 сохраняют параметры серверов`() {
        val body = listOf(
            "\uFEFF# comment", "ss://other", "",
            "$vless?type=xhttp&pbk=abc==&extra=%7B%22mode%22%3A%22auto%22%7D#Берлин 🇩🇪",
            "trojan://a%40b%3Ac%2B%20d@[2001:db8::1]:65535",
            vmess("""{"add":"2001:db8::2","id":"${id.uppercase()}","port":1}"""),
            vmess("""{"add":"edge.invalid","id":"${id.replace("-", "")}","port":"8443"}"""),
        ).joinToString("\r\n")
        for (raw in listOf(body, encoded(body).chunked(64).joinToString("\n"))) {
            val servers = SubscriptionParser.parseServers(raw, "text/plain; charset=utf-8")
            assertEquals(listOf("vless", "trojan", "vmess", "vmess"), servers.map { it.protocol })
            assertEquals(listOf(443, 65535, 1, 8443), servers.map { it.port })
            assertEquals("Берлин 🇩🇪", servers[0].remark)
            assertEquals("abc==", servers[0].pbk)
            assertEquals("auto", servers[0].mode)
            assertEquals("a@b:c+ d", servers[1].password)
            assertEquals("2001:db8::2", servers[2].address)
        }
    }

    @Test fun `при отсутствии порта сохраняется значение по умолчанию`() {
        val body = listOf(
            "vless://$id@[2001:db8::1]", "trojan://p:ass@edge.invalid",
            vmess("""{"add":"edge.invalid","id":"$id"}"""),
        ).joinToString("\n")
        assertEquals(listOf(443, 443, 443), SubscriptionParser.parseServers(body).map { it.port })
    }
}
