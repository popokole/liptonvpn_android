package com.lipton.vpn.data

import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.ServerStatusList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

// ─────────────────────────────────────────────────────────────────────────────
//  Выбор и проверка серверов (без Android, покрыто юнит-тестами). Повторяет
//  логику Windows-клиента: сервер по умолчанию, скрытие офлайн-серверов и
//  замер пинга без случайного разброса.
// ─────────────────────────────────────────────────────────────────────────────

private val RU = Locale("ru")

private fun isAutoBalanceRemark(remark: String): Boolean {
    val r = remark.lowercase(RU)
    return "баланс" in r || "balance" in r || "auto" in r || "авто" in r || "⚖" in remark
}

private fun isBypassRemark(remark: String): Boolean {
    val r = remark.lowercase(RU)
    return "обход" in r || "bypass" in r
}

/**
 * Сервер по умолчанию, когда человек сам ничего не выбирал: «Авто-баланс»
 * (он сам ведёт на быстрый узел), иначе с наименьшим пингом, иначе первый.
 */
fun List<Server>.defaultServer(): Server? =
    firstOrNull { isAutoBalanceRemark(it.remark) && !isBypassRemark(it.remark) }
        ?: filter { it.ping != null }.minByOrNull { it.ping!! }
        ?: firstOrNull()

/** Нельзя приписывать работающий туннель другому серверу после обновления подписки. */
internal fun List<Server>.selectedServer(id: String?, tunnelActive: Boolean): Server? =
    firstOrNull { it.id == id } ?: if (tunnelActive) null else defaultServer()

/** Название для сверки со статусом: без флага и значков, до « · » («🇩🇪 Германия · Берлин» → «германия»). */
fun serverTitle(remark: String): String {
    val i = remark.indexOfFirst { it.isLetterOrDigit() }
    val name = if (i > 0) remark.substring(i) else remark
    return name.split(Regex("\\s+[·|—–-]\\s+")).first().trim().lowercase(RU)
}

/**
 * Серверы, которые бэкенд (GET /status/servers) отметил «down», не показываем.
 * «unknown», нет статуса или он устарел (stale) — показываем: не знаем — не прячем.
 * Выбранный сервер оставляем; если спрятать пришлось бы всё — показываем всё.
 */
fun hideOffline(servers: List<Server>, status: ServerStatusList?, keepId: String?): List<Server> {
    if (status == null || status.stale) return servers
    val down = status.servers.orEmpty()
        .filter { it.status == "down" }
        .map { it.name.trim().lowercase(RU) }
        .filter { it.isNotEmpty() }
        .toSet()
    if (down.isEmpty()) return servers
    val visible = servers.filter { it.id == keepId || serverTitle(it.remark) !in down }
    return visible.ifEmpty { servers }
}

/** Общий замер только для одного адреса и транспорта. Учётные данные, ключи и extra исключены. */
fun endpointKey(s: Server): String {
    val fields = listOf(
        s.address, s.port.toString(), s.sni, s.protocol, s.network, s.security, s.flow,
        s.host, s.path, s.serviceName, s.mode, s.headerType, s.alpn, s.fp, s.cipher, s.authority, s.spx,
    )
    // Длины разделяют поля даже с двоеточиями. Хеш скрывает исходные пути и имена в ключе.
    val endpoint = fields.joinToString("") {
        val value = it.orEmpty()
        "${value.length}:$value"
    }
    return MessageDigest.getInstance("SHA-256").digest(endpoint.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

// Ручной замер и обновление подписки могут идти одновременно.
private const val MAX_CONCURRENT_PINGS = 3
private val pingSlots = Semaphore(MAX_CONCURRENT_PINGS)

private class PingGroup(val server: Server) {
    var best: Long? = null
}

/**
 * Для каждой группы [endpointKey] делаем [samples] замеров TCP подряд и берём
 * лучший результат в миллисекундах. Лимит [concurrency] действует в пределах
 * общего лимита [MAX_CONCURRENT_PINGS] для всех одновременных проверок.
 *
 * @return id сервера → мс или null
 */
suspend fun measureServers(
    servers: List<Server>,
    samples: Int = 3,
    concurrency: Int = MAX_CONCURRENT_PINGS,
    measureOnce: suspend (Server) -> Long?,
): Map<String, Long?> = coroutineScope {
    val groups = mutableMapOf<String, PingGroup>()
    val byId = servers.associate { server ->
        ensureActive()
        server.id to groups.getOrPut(endpointKey(server)) { PingGroup(server) }
    }

    suspend fun measureBest(server: Server): Long? {
        var best: Long? = null
        for (sample in 0 until samples) {
            // Блокирующий TCP-замер может вернуться уже после отмены.
            currentCoroutineContext().ensureActive()
            val ms = try {
                measureOnce(server)
            } catch (cancel: CancellationException) {
                this@coroutineScope.cancel(cancel)
                throw cancel
            } catch (_: Exception) {
                null
            } ?: continue
            if (best == null || ms < best) best = ms
        }
        return best
    }

    val queue = ConcurrentLinkedQueue(groups.values)
    val workers = minOf(groups.size, concurrency.coerceIn(1, MAX_CONCURRENT_PINGS))
    List(workers) {
        async {
            while (true) {
                ensureActive()
                val group = queue.poll() ?: break
                pingSlots.withPermit { group.best = measureBest(group.server) }
            }
        }
    }.awaitAll()
    byId.mapValues { (_, group) -> group.best }
}
