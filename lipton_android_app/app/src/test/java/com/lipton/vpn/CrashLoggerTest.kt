package com.lipton.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class CrashLoggerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyTypesAndSafeFramesReachDiskAndSupport() {
        val file = folder.newFile()
        val cause = IOException("https://alice:pass@example.invalid/?access_token=secret").apply {
            stackTrace = arrayOf(StackTraceElement("com.lipton.vpn.Client", "load", "privateKey=secret", 42))
        }
        val error = IllegalStateException("произвольный текст\nAuthorization: Bearer abc.def.ghi", cause).apply {
            addSuppressed(Exception("vless://user@host.invalid:443?pbk=secret"))
            stackTrace = arrayOf(
                StackTraceElement("com.lipton.vpn.Main", "start", "https://example.invalid", 12),
                StackTraceElement("user:pass@host", "connect", null, 2),
                StackTraceElement("com.lipton.vpn.Client", "token=secret", null, 3),
                StackTraceElement("com.lipton.vpn.Client", "abc.def.ghi", null, 4),
                StackTraceElement("com.lipton.vpn.Client", "call\npassword", null, 5),
                StackTraceElement("com.lipton.vpn.Client", "abcd1234-1234-4567-89ab-123456789abc", null, 6),
            )
        }

        CrashLogger.writeCrash(file, error)
        val saved = file.readLines()
        assertTrue(saved.first().matches(Regex("""Сбой \d{2}\.\d{2}\.\d{4} \d{2}:\d{2}:\d{2}""")))
        assertEquals(
            listOf(
                "java.lang.IllegalStateException",
                "    at com.lipton.vpn.Main.start:12",
                "Причина — java.io.IOException",
                "    at com.lipton.vpn.Client.load:42",
            ),
            saved.drop(1),
        )
        assertEquals(saved, CrashLogger.readCrashAndClear(file))
        assertFalse(file.exists())
        assertNull(CrashLogger.readCrashAndClear(file))
    }

    @Test fun longLibraryStackKeepsTheThrowSiteAndAppFrames() {
        val file = folder.newFile()
        val error = Exception().apply {
            stackTrace = Array(1_000) { i ->
                when (i) {
                    50 -> StackTraceElement("com.lipton.vpn.Main", "a".repeat(10_000), null, 5)
                    51 -> StackTraceElement("com.lipton.vpn.Main\$1", "invokeSuspend", null, 9)
                    else -> StackTraceElement("java.net.Socket", "read", null, i + 1)
                }
            }
        }
        CrashLogger.writeCrash(file, error)
        val lines = requireNotNull(CrashLogger.readCrashAndClear(file))
        assertEquals("    at java.net.Socket.read:1", lines[2])
        assertTrue("    at com.lipton.vpn.Main\$1.invokeSuspend:9" in lines)
        assertTrue(lines.size <= 10)
    }

    @Test fun deepCausesAndLargeFramesStayWithinBudget() {
        val file = folder.newFile()
        val message = "x".repeat(100_000)
        val frames = Array(100) { StackTraceElement("com.lipton.vpn.Main", "f".repeat(169), null, 123) }
        var error: Throwable? = null
        repeat(30) { error = IOException(message, error).apply { stackTrace = frames } }
        CrashLogger.writeCrash(file, requireNotNull(error))
        assertTrue(file.length() in 1L..8192L)
        val lines = requireNotNull(CrashLogger.readCrashAndClear(file))
        assertEquals(37, lines.size)
        assertEquals(3, lines.count { it.startsWith("Причина") })
        assertTrue(lines.all { it.length <= 200 })
    }

    @Test fun cyclicCausesStopWithoutFormattingExceptions() {
        val file = folder.newFile()
        val error = object : RuntimeException() {
            override val message: String get() = error("Нельзя читать сообщение")
            override fun toString(): String = error("Нельзя выводить исключение")
        }
        error.stackTrace = emptyArray()
        error.initCause(IOException("секрет", error).apply { stackTrace = emptyArray() })
        CrashLogger.writeCrash(file, error)
        assertEquals(
            listOf(error.javaClass.name, "Причина — java.io.IOException"),
            requireNotNull(CrashLogger.readCrashAndClear(file)).drop(1),
        )
    }

    @Test fun oldMalformedAndOversizedReportsAreDiscardedAndDeleted() {
        val file = folder.newFile()
        val start = "Сбой 01.01.2026 12:00:00\njava.lang.Exception"
        for (text in listOf(
            "",
            "=== CRASH old ===\nThread: secret\njava.lang.Exception: password",
            "$start: secret",
            "$start\n    at com.lipton.vpn.Main.load:1\nAuthorization: Bearer secret",
            "$start\n    at com.lipton.vpn.Main." + "a".repeat(250),
            start + "\n    at a.b".repeat(40),
            "x".repeat(100_000),
        )) {
            file.writeText(text)
            assertNull(CrashLogger.readCrashAndClear(file))
            assertFalse(file.exists())
        }
    }
}
