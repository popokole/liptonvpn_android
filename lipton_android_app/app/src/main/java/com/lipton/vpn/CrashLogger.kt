package com.lipton.vpn

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashLogger {
    private const val FILE = "last_crash.txt"
    private const val MAX_BYTES = 8 * 1024
    private const val MAX_ERRORS = 4
    private const val MAX_FRAMES = 8
    private const val MAX_SCANNED_FRAMES = 256
    private const val MAX_LINES = 1 + MAX_ERRORS * (1 + MAX_FRAMES)
    private const val MAX_LINE = 200
    private const val CAUSE = "Причина — "

    private const val METHOD = """[A-Za-z_$][A-Za-z0-9_$]*(?:-(?:impl|[A-Za-z0-9_-]{7}))?|<init>|<clinit>"""
    private val header = Regex("""Сбой [0-9]{2}\.[0-9]{2}\.[0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2}""")
    private val type = Regex("""[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)*""")
    private val causeLine = Regex("$CAUSE${type.pattern}")
    private val frame = Regex("""    at ${type.pattern}\.(?:$METHOD)(?::[0-9]{1,10})?""")

    @Synchronized
    fun install(context: Context) {
        val default = Thread.getDefaultUncaughtExceptionHandler()
        if (default is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(context.applicationContext, default))
    }

    private class Handler(
        private val context: Context,
        private val default: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            runCatching { writeCrash(File(context.filesDir, FILE), throwable) }
            default?.uncaughtException(thread, throwable)
        }
    }

    internal fun writeCrash(file: File, throwable: Throwable) {
        // Сообщения, имена потоков и файлов могут содержать данные подключения.
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())
        val lines = mutableListOf("Сбой $time")
        val seen = mutableListOf<Throwable>()
        var cause: Throwable? = throwable
        while (seen.size < MAX_ERRORS) {
            val error = cause ?: break
            if (seen.any { it === error }) break
            val prefix = if (seen.isEmpty()) "" else CAUSE
            val name = error.javaClass.name.takeIf {
                it.length <= MAX_LINE - prefix.length && type.matches(it)
            } ?: Throwable::class.java.name
            lines += prefix + name
            seen += error

            // Сохраняем начало стека и оставляем место для вызовов приложения.
            var count = 0
            for (element in error.stackTrace.asSequence().take(MAX_SCANNED_FRAMES)) {
                if (count >= MAX_FRAMES / 2 && !element.className.startsWith("com.lipton.vpn.")) continue
                lines += element.diagnosticLine() ?: continue
                if (++count == MAX_FRAMES) break
            }
            if (seen.size < MAX_ERRORS) cause = error.cause
        }
        val bytes = lines.joinToString("\n").toByteArray()
        if (bytes.size <= MAX_BYTES) file.writeBytes(bytes)
    }

    private fun StackTraceElement.diagnosticLine(): String? {
        if (className.length > MAX_LINE || methodName.length > MAX_LINE || '.' in methodName) return null
        val location = if (lineNumber > 0) ":$lineNumber" else ""
        val line = "    at $className.$methodName$location"
        return line.takeIf { it.length <= MAX_LINE && frame.matches(it) }
    }

    fun readAndClear(context: Context): List<String>? =
        readCrashAndClear(File(context.applicationContext.filesDir, FILE))

    internal fun readCrashAndClear(file: File): List<String>? {
        if (!file.isFile) return null
        return try {
            val size = file.length()
            if (size !in 1L..MAX_BYTES.toLong()) return null
            val bytes = ByteArray(size.toInt())
            DataInputStream(file.inputStream()).use { it.readFully(bytes) }
            val lines = bytes.toString(Charsets.UTF_8).split('\n', limit = MAX_LINES + 1)
            // Старые отчёты содержат полный текст исключения и не должны попасть в поддержку.
            if (lines.size !in 2..MAX_LINES || lines.any { it.length > MAX_LINE }) return null
            if (!header.matches(lines[0]) || !type.matches(lines[1])) return null
            if (lines.drop(2).any { !frame.matches(it) && !causeLine.matches(it) }) return null
            lines
        } catch (_: Exception) {
            null
        } finally {
            file.delete()
        }
    }
}
