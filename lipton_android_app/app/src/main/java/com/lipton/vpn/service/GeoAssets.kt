package com.lipton.vpn.service

import android.content.Context
import android.util.Log
import com.lipton.vpn.BuildConfig
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile

@Synchronized
internal fun prepareGeoAssets(context: Context): String {
    val dir = File(context.filesDir, "xray")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Не удалось создать каталог геобаз")

    val files = listOf(File(dir, "geoip.dat"), File(dir, "geosite.dat"))
    val marker = File(dir, ".geo-cache")
    val cached = try {
        if (marker.isFile) marker.readLines() else emptyList()
    } catch (_: IOException) {
        emptyList()
    }
    val version = BuildConfig.VERSION_CODE.toString()
    val pending = files.filterNot {
        cached.firstOrNull() == version && it.isFile && it.length() > 0 && it.geoStamp() in cached
    }
    if (pending.isEmpty()) return dir.absolutePath

    // У старых версий приложения нет меток. Заведомо обрезанные копии не используем.
    val canFallBack = files.all { file ->
        val stamp = cached.firstOrNull { it.startsWith("${file.name} ") }
        file.isFile && file.length() > 0 && (stamp == null || stamp == file.geoStamp())
    }
    var published = false
    try {
        // Сначала проверяем обе базы. До конца распаковки рабочие файлы не трогаем.
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            pending.forEach { file -> apk.extractGeoFile(file) }
        }
        pending.forEach { it.publishGeoFile() }
        published = true
        marker.geoTemp().writeText(files.joinToString("\n", prefix = "$version\n") { it.geoStamp() })
        marker.publishGeoFile()
    } catch (e: IOException) {
        if (!published && !canFallBack) throw e
        Log.w("LiptonVPN", "Не удалось обновить геобазы, используем локальные файлы", e)
    } finally {
        pending.forEach { it.geoTemp().delete() }
        marker.geoTemp().delete()
    }
    return dir.absolutePath
}

private fun File.geoStamp() = "$name ${length()} ${lastModified()}"

private fun File.geoTemp() = File(parentFile, "$name.tmp")

private fun ZipFile.extractGeoFile(file: File) {
    val entry = getEntry("assets/xray/${file.name}")
        ?: throw IOException("В приложении нет ${file.name}")
    val temp = file.geoTemp()
    val crc = CRC32()
    CheckedInputStream(getInputStream(entry), crc).use { input ->
        temp.outputStream().use { output ->
            val copied = input.copyTo(output, 64 * 1024)
            if (copied == 0L || copied != entry.size || temp.length() != copied || crc.value != entry.crc) {
                throw IOException("Повреждён файл ${file.name}")
            }
            output.fd.sync()
        }
    }
}

private fun File.publishGeoFile() {
    // Временный файл в том же каталоге, замена без удаления старой копии.
    if (!geoTemp().renameTo(this)) throw IOException("Не удалось заменить $name")
}
