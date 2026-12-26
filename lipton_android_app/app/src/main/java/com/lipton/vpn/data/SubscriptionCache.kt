package com.lipton.vpn.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.Subscription
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.StringReader

internal class SubscriptionCache(
    private val store: DataStore<Preferences>,
    private val key: Preferences.Key<String>,
) {
    private data class Snapshot(
        val subscriptions: List<Subscription>,
        val damaged: Boolean = false,
        val repairSource: JsonArray? = null,
    )

    val flow: Flow<List<Subscription>> = store.data.map { it[key] }.distinctUntilChanged().map { json ->
        val snapshot = decode(json)
        // Виджеты и фоновые задачи могут читать кэш до запуска экрана выбора сервера.
        if (snapshot.repairSource != null) repairServerIds() else snapshot.subscriptions
    }.distinctUntilChanged()

    suspend fun repairServerIds(): List<Subscription> = update { it }

    suspend fun update(
        requireValid: Boolean = false,
        checkOwner: (Preferences) -> Unit = {},
        transform: (List<Subscription>) -> List<Subscription>,
    ): List<Subscription> {
        lateinit var updated: List<Subscription>
        store.edit { prefs ->
            checkOwner(prefs)
            val snapshot = decode(prefs[key])
            if (snapshot.damaged) {
                // Частичный список годится только для чтения. Фоновый пинг мог прийти уже после порчи.
                check(!requireValid) { "Не удалось прочитать сохранённые подписки" }
                updated = snapshot.subscriptions
                return@edit
            }
            val current = snapshot.repairSource?.let { source ->
                val repaired = repairIds(snapshot.subscriptions, source)
                // Сохраняем также поля старых версий, которых уже нет в модели.
                prefs[key] = source.toString()
                repaired
            } ?: snapshot.subscriptions
            updated = transform(current)
            if (updated != current) {
                val json = gson.toJson(updated)
                val next = decode(json)
                check(!next.damaged && next.repairSource == null) { "Не удалось сохранить подписки" }
                prefs[key] = json
            }
        }
        return updated
    }

    private fun repairIds(subs: List<Subscription>, source: JsonArray): List<Subscription> {
        // Без предыдущего списка сохраняем первое вхождение каждого ID в исходном порядке.
        val repaired = reuseServerIds(emptyList(), subs.flatMap { it.servers }).iterator()
        return subs.mapIndexed { index, sub ->
            val servers = source[index].asJsonObject.getAsJsonArray("servers")
            sub.copy(servers = servers.map { element ->
                val server = repaired.next()
                element.asJsonObject.addProperty("id", server.id)
                server
            })
        }
    }

    private fun decode(json: String?): Snapshot {
        if (json == null) return Snapshot(emptyList())
        val array = try {
            val reader = JsonReader(StringReader(json))
            val root = gson.getAdapter(JsonElement::class.java).read(reader)
            require(reader.peek() == JsonToken.END_DOCUMENT)
            root.asJsonArray
        } catch (_: Exception) {
            return Snapshot(emptyList(), damaged = true)
        }

        val parsed = array.mapNotNull { entry ->
            try { decodeSubscription(entry.asJsonObject) } catch (_: Exception) { null }
        }
        // По ID подписки применяются удаления и обновления. Не выбираем владельца наугад.
        val counts = parsed.groupingBy { it.id }.eachCount()
        val unique = parsed.filter { counts[it.id] == 1 }
        val seen = hashSetOf<String>()
        val ready = unique.filter { sub -> sub.servers.all { it.id.isNotBlank() && seen.add(it.id) } }
        if (unique.size != array.size()) return Snapshot(ready, damaged = true)
        return Snapshot(unique, repairSource = array.takeIf { ready.size != unique.size })
    }

    private fun decodeSubscription(entry: JsonObject): Subscription {
        require(entry.hasString("id") && entry.hasString("name") && entry.hasString("url"))
        require(entry["servers"]?.isJsonArray == true && entry["userInfo"]?.isJsonObject == true)
        require(!entry.has("isTrial") || entry["isTrial"].asJsonPrimitive.isBoolean)
        entry.checkLongs("addedAt", "lastUpdated")
        entry.getAsJsonObject("userInfo").checkLongs("upload", "download", "total", "expire")
        for (element in entry.getAsJsonArray("servers")) {
            val server = element.asJsonObject
            require(server.hasString("remark"))
            val port = server["port"]?.asJsonPrimitive?.asString?.toIntOrNull()
            require(port != null && port in 1..65535)
            server.checkLongs("addedAt")
            if (server["ping"]?.isJsonNull == false) server.checkLongs("ping")
            if (server.has("alterId")) require(server["alterId"].asJsonPrimitive.asString.toIntOrNull() != null)
            // Gson обходит конструктор Kotlin. Старым записям возвращаем значения по умолчанию,
            // а отсутствующий ID оставляем пустым до общей транзакции восстановления.
            if (server["id"]?.isJsonNull == true) server.remove("id")
            for ((field, default) in serverStrings) {
                if (!server.has(field)) server.add(field, default) else require(server.hasString(field))
            }
        }

        val sub = gson.fromJson(entry, Subscription::class.java)
        require(sub.id.isNotBlank())
        if (sub.isTrial) {
            require(normalizeSubscriptionUrl(sub.url).toHttpUrlOrNull()?.isHttps == true)
        } else {
            validateSubscriptionUrl(sub.url)
        }
        for (server in sub.servers) {
            require(server.address.isNotBlank())
            when (server.protocol) {
                "vless", "vmess" -> require(server.uuid.isNotBlank())
                "trojan" -> require(server.password.isNotBlank())
                else -> error("Неизвестный протокол")
            }
        }
        return sub
    }

    private fun JsonObject.hasString(field: String): Boolean =
        get(field)?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString } == true

    private fun JsonObject.checkLongs(vararg fields: String) {
        for (field in fields) {
            if (has(field)) require(get(field).asJsonPrimitive.asString.toLongOrNull() != null)
        }
    }

    private companion object {
        val gson = Gson()
        val serverStrings = gson.toJsonTree(
            Server(id = "", protocol = "", address = "", port = 0, remark = ""),
        ).asJsonObject.entrySet().filter { it.value.isJsonPrimitive && it.value.asJsonPrimitive.isString }
    }
}
