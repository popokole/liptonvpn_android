package com.lipton.vpn.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.Reader
import java.io.StringReader

class DiagnosticLinesTest {
    private fun diagnostics(text: String, fragment: Int = 1): List<String> {
        val reader = object : StringReader(text) {
            override fun read(buffer: CharArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(fragment, length))
        }
        return buildList { reader.readDiagnosticLines { add(it) } }
    }

    @Test fun whitespaceIsNormalizedOnlyWithinOneLine() {
        assertTrue(diagnostics("").isEmpty())
        assertEquals(
            listOf("no route to host"),
            diagnostics("connection\nrefused\r\nNO  ROUTE\tTO HOST\n\n"),
        )
    }

    @Test fun fragmentedReadsKeepClassifierPhrasesAcrossCrLfAndEof() {
        val phrases = listOf(
            "vpn traffic timeout", "xray startup timeout", "i/o timeout",
            "connection timed out", "context deadline exceeded",
            "network is unreachable", "no route to host", "network unreachable",
            "no such host", "connection refused",
        )
        val text = "\r\n" + phrases.joinToString("\r\n") { "dial: ${it.uppercase()}" }
        for (size in listOf(1, 2, 7, 512)) assertEquals(phrases, diagnostics(text, size))
        assertEquals(
            listOf("dns | fail", "dns | error", "[tun2socks] | error"),
            diagnostics("app/dns: failed to lookup\rDNS ERROR\n[tun2socks] level=error"),
        )
    }

    @Test fun onlyKnownPhrasesSurviveSecretsAndLinks() {
        val uuid = "12345678-1234-4567-89ab-123456789abc"
        val text = """
            GET https://alice:pass@dns.example.invalid/error?token=private connection refused
            VLESS://$uuid@host.invalid:443?pbk=private&sid=secret#dns-fail i/o timeout
            $uuid username=alice password="secret phrase" user:pass@host.invalid
            Authorization: Bearer abc.def.ghi
            Authorization: Basic YWxpY2U6cGFzcw==
            {"access_token":"secret","privateKey":"secret","password":"secret"} no such host
            token=secret api_key=secret cookie=session-secret
        """.trimIndent()
        assertEquals(listOf("connection refused", "i/o timeout", "no such host"), diagnostics(text))
    }

    @Test fun aLongLineKeepsSplitPhrasesWithoutEmittingFragments() {
        val text = "x".repeat(504) + " context deadline exceeded " +
            "error ".repeat(50_000) + "password=secret connection refused\nno such host"
        val lines = diagnostics(text, 73)
        assertEquals(listOf("context deadline exceeded | connection refused | error", "no such host"), lines)
        assertTrue(lines.all { it.toByteArray().size <= 2048 })
    }

    @Test fun longUrlCannotInjectDiagnosticsAcrossBlocks() {
        val text = "x".repeat(504) + " https://" + "dns/error/".repeat(5000) +
            "\r\n" + "VLESS://dns.invalid/fail connection timed out"
        assertEquals(listOf("connection timed out"), diagnostics(text, 123))
    }

    @Test fun completedLinesAreEmittedBeforeNextReadAndCallerOwnsReader() {
        val lines = mutableListOf<String>()
        var closed = false
        val reader = object : Reader() {
            var first = true
            override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                if (!first) {
                    assertEquals(listOf("error"), lines)
                    throw IOException("Поток закрыт")
                }
                first = false
                val part = "error\ndns"
                part.toCharArray(buffer, offset)
                return part.length
            }

            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { reader.readDiagnosticLines { lines.add(it) } }
        assertEquals(listOf("error"), lines)
        assertFalse(closed)
    }
}
