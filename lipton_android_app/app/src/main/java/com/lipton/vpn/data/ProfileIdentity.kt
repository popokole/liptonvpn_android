package com.lipton.vpn.data

import com.lipton.vpn.data.model.Server
import java.util.UUID

// Сохраняем полное название и параметры транспорта, включая регистр пути и serviceName.
private fun Server.profileKey() = copy(id = "", addedAt = 0L, ping = null)

internal fun reuseServerIds(previous: List<Server>, fresh: List<Server>): List<Server> {
    // В повреждённом кэше выбранному ID соответствовала первая строка в старом порядке.
    val reserved = mutableSetOf<String>()
    val ownsId = previous.map { it.id.isNotBlank() && reserved.add(it.id) }
    val remaining = previous.indices.toMutableSet()
    val matched = IntArray(fresh.size) { -1 }

    fun matchBy(key: (Server) -> Server) {
        if (remaining.isEmpty()) return
        val candidates = mutableMapOf<Server, ArrayDeque<Int>>()
        for (i in remaining) {
            candidates.getOrPut(key(previous[i])) { ArrayDeque() }.addLast(i)
        }
        for ((i, server) in fresh.withIndex()) {
            if (matched[i] != -1) continue
            val oldIndex = candidates[key(server)]?.removeFirstOrNull() ?: continue
            matched[i] = oldIndex
            remaining.remove(oldIndex)
        }
    }

    // Сначала разбираем все точные совпадения, затем учитываем смену учётных данных и ключей Reality.
    matchBy { it.profileKey() }
    matchBy { it.profileKey().copy(uuid = "", password = "") }
    matchBy { it.profileKey().copy(pbk = "", sid = "") }
    matchBy { it.profileKey().copy(uuid = "", password = "", pbk = "", sid = "") }

    return fresh.mapIndexed { i, server ->
        val oldIndex = matched[i]
        val old = previous.getOrNull(oldIndex)
        val id = when {
            old != null && ownsId[oldIndex] -> old.id
            server.id.isNotBlank() && reserved.add(server.id) -> server.id
            else -> generateSequence { UUID.randomUUID().toString() }.first { reserved.add(it) }
        }
        server.copy(id = id, addedAt = old?.addedAt ?: server.addedAt)
    }
}
