package com.lipton.vpn.service

import java.io.Reader

// Два буфера по 512 символов UTF-16. В вывод попадают только готовые фразы.
private const val BLOCK_CHARS = 512
private val diagnosticPhrases = listOf(
    "vpn traffic timeout", "xray startup timeout", "i/o timeout",
    "connection timed out", "context deadline exceeded",
    "network is unreachable", "no route to host", "network unreachable",
    "no such host", "connection refused", "dns", "[tun2socks]", "error", "fail",
    "connection reset by peer", "broken pipe", "unexpected eof", "permission denied",
    "address already in use", "tls handshake timeout", "too many open files",
)
private val overlap = diagnosticPhrases.maxOf { it.length } - 1

/**
 * Читает до EOF, не закрывая поток. Для каждой строки с известными признаками
 * ошибки вызывает [emit] один раз. Прочий текст, включая секреты, отбрасывает.
 */
internal fun Reader.readDiagnosticLines(emit: (String) -> Unit) {
    val input = CharArray(BLOCK_CHARS)
    val window = StringBuilder(BLOCK_CHARS)
    val found = BooleanArray(diagnosticPhrases.size)
    var inUrl = false

    fun scan() {
        diagnosticPhrases.forEachIndexed { index, phrase ->
            if (!found[index] && window.indexOf(phrase) >= 0) found[index] = true
        }
    }

    fun finishLine() {
        if (window.isEmpty()) return
        scan()
        if (found.any { it }) {
            emit(diagnosticPhrases.filterIndexed { index, _ -> found[index] }.joinToString(" | "))
            found.fill(false)
        }
        window.clear()
        inUrl = false
    }

    while (true) {
        val count = read(input)
        if (count < 0) break
        for (i in 0 until count) {
            val c = input[i]
            if (c == '\r' || c == '\n') {
                finishLine()
                continue
            }
            if (c.isWhitespace()) {
                inUrl = false
                if (window.lastOrNull() == ' ') continue
                window.append(' ')
            } else {
                if (inUrl) continue
                if (c == '/' && window.endsWith(":/")) inUrl = true
                window.append(c.lowercaseChar())
            }
            if (window.length == BLOCK_CHARS) {
                scan()
                // Фраза может начаться в конце блока и закончиться в следующем.
                window.delete(0, window.length - overlap)
            }
        }
    }
    finishLine()
}
