package com.lipton.vpn.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.data.model.UserInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionCacheTest {
    private val key = stringPreferencesKey("subscriptions")
    private val gson = Gson()
    private val server = Server(
        id = "first", protocol = "vless", address = "edge.invalid", port = 443, remark = "Берлин",
        uuid = "e74922db-89e2-459b-9a52-130fad880667", ping = 75L, addedAt = 123L,
    )
    private val sub = Subscription(
        id = "main", url = "https://${SUBSCRIPTION_DOMAINS.first()}/main",
        servers = listOf(server), addedAt = 10L, lastUpdated = 20L, userInfo = UserInfo(expire = 300L),
    )
    private val trial = sub.copy(
        id = "trial", isTrial = true, url = "https://guest.invalid:8443/access",
        servers = listOf(server.copy(id = "guest", protocol = "trojan", uuid = "", password = "p@ss")),
    )

    private inner class MemoryStore(json: String? = null) : DataStore<Preferences> {
        override val data = MutableStateFlow(json?.let { preferencesOf(key to it) } ?: emptyPreferences())
        val raw get() = data.value[key]
        var writes = 0

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            if (next != data.value) writes++
            data.value = next
            return next
        }
    }

    private fun entry(change: JsonObject.() -> Unit): JsonObject =
        gson.toJsonTree(sub).asJsonObject.apply(change)

    private fun JsonObject.serverRow() = getAsJsonArray("servers")[0].asJsonObject

    private suspend fun assertDamaged(json: String, visible: List<Subscription> = emptyList()) {
        val store = MemoryStore(json)
        val cache = SubscriptionCache(store, key)
        assertEquals(visible, cache.flow.first())
        assertEquals(visible, cache.repairServerIds())
        assertEquals(visible, cache.update { error("Нельзя менять неполный список") })
        val failure = runCatching { cache.update(requireValid = true) { listOf(sub) } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(json, store.raw)
        assertEquals(0, store.writes)
    }

    @Test fun `отсутствие кэша и пустой список допускают добавление, испорченный JSON защищён от записи`() = runBlocking {
        for (initial in listOf(null, "[]")) {
            val store = MemoryStore(initial)
            val cache = SubscriptionCache(store, key)
            assertTrue(cache.flow.first().isEmpty())
            cache.update(requireValid = true) { it + sub }
            assertEquals(listOf(sub), cache.flow.first())
        }
        for (json in listOf("", "null", "{}", "[", "[null]", "[{}]", "[] []", "[,]")) assertDamaged(json)
    }

    @Test fun `null и пропуски в обязательных полях не ломают соседнюю подписку`() = runBlocking {
        val healthy = gson.toJson(trial)
        for (field in listOf("id", "url", "name", "servers", "userInfo")) {
            assertDamaged("[${entry { add(field, JsonNull.INSTANCE) }},$healthy]", listOf(trial))
            assertDamaged("[$healthy,${entry { remove(field) }}]", listOf(trial))
        }
        for (field in listOf("protocol", "address", "port", "remark", "uuid", "network", "sni", "cipher")) {
            val bad = entry { serverRow().add(field, JsonNull.INSTANCE) }
            assertDamaged("[$bad,$healthy]", listOf(trial))
        }
        assertDamaged("[${entry { getAsJsonArray("servers").add(JsonNull.INSTANCE) }}]")
        assertDamaged("[${entry { getAsJsonObject("userInfo").add("expire", JsonNull.INSTANCE) }}]")
        assertDamaged("[${entry { serverRow().remove("port") }}]")
    }

    @Test fun `некорректные порты, протоколы и ссылки не попадают в кэш`() = runBlocking {
        for (port in listOf<Number>(-1, 0, 65536, 443.5, 4294967739L)) {
            assertDamaged("[${entry { serverRow().addProperty("port", port) }}]")
        }
        for (bad in listOf(
            server.copy(protocol = "other"), server.copy(address = " "), server.copy(uuid = ""),
            server.copy(protocol = "vmess", uuid = " "), server.copy(protocol = "trojan", password = ""),
        )) assertDamaged(gson.toJson(listOf(sub.copy(servers = listOf(bad)))))
        for (bad in listOf(
            sub.copy(url = trial.url), sub.copy(url = ""), trial.copy(url = "http://guest.invalid/token"),
            trial.copy(url = "https://"), trial.copy(url = "file:///local"),
        )) assertDamaged(gson.toJson(listOf(bad)))
    }

    @Test fun `неоднозначный ID подписки не используется для замены или удаления`() = runBlocking {
        assertDamaged(gson.toJson(listOf(sub.copy(id = " "))))
        val duplicate = sub.copy(url = sub.url + "-other", servers = listOf(server.copy(id = "other")))
        assertDamaged(gson.toJson(listOf(sub, trial, duplicate)), listOf(trial))
    }

    @Test fun `старые ссылки и значения по умолчанию читаются без лишней перезаписи`() = runBlocking {
        for (scheme in listOf("http", "liptonvpn")) {
            val url = "$scheme://${SUBSCRIPTION_DOMAINS.last()}/old?format=raw%2Bjson"
            val json = """[{"id":"main","name":"Архив","url":"$url","userInfo":{},
                "servers":[{"id":"first","protocol":"vmess","address":"edge.invalid","port":1,
                "uuid":"${server.uuid}","remark":"Берлин"}]}]"""
            val store = MemoryStore(json)
            val cache = SubscriptionCache(store, key)
            val old = cache.flow.first().single()
            assertEquals(url, old.url)
            assertEquals(server.copy(protocol = "vmess", port = 1, addedAt = 0L, ping = null), old.servers.single())
            assertEquals(json, store.raw)
            cache.update { it.mergePings(old, mapOf("first" to 15L)) }
            assertEquals(15L, cache.flow.first().single().servers.single().ping ?: -1L)
        }
    }

    @Test fun `пустые, отсутствующие и повторные ID серверов исправляются один раз для всего списка`() = runBlocking {
        val extra = JsonObject().apply { addProperty("mode", "auto") }
        val full = server.copy(
            network = "xhttp", mode = "auto", xhttpExtra = extra, path = "/Api", security = "reality",
            pbk = "key==", sid = "short", spx = "/old", authority = "edge.invalid", headerType = "http",
        )
        val main = sub.copy(servers = listOf(full, server.copy(id = " "), server, server, server.copy(id = "")))
        val guest = trial.copy(servers = listOf(trial.servers.single().copy(id = "first", port = 65535)))
        val rows = gson.toJsonTree(listOf(main, guest)).asJsonArray
        val servers = rows[0].asJsonObject.getAsJsonArray("servers")
        servers[0].asJsonObject.addProperty("legacy", "preserve")
        servers[2].asJsonObject.remove("id")
        servers[3].asJsonObject.add("id", JsonNull.INSTANCE)
        val store = MemoryStore(rows.toString())
        val cache = SubscriptionCache(store, key)

        val fixed = cache.flow.first()
        val ids = fixed.flatMap { it.servers }.map { it.id }
        assertEquals(6, ids.toSet().size)
        assertTrue(ids.all { it.isNotBlank() })
        assertEquals("first", ids.first())
        assertEquals(main.copy(servers = main.servers.mapIndexed { i, s -> s.copy(id = ids[i]) }), fixed[0])
        assertEquals(guest.copy(servers = listOf(guest.servers.single().copy(id = ids.last()))), fixed[1])
        val saved = JsonParser.parseString(store.raw!!).asJsonArray[0].asJsonObject
        assertEquals("preserve", saved.serverRow()["legacy"].asString)
        assertEquals(fixed, cache.repairServerIds())
        assertEquals(fixed, SubscriptionCache(store, key).flow.first())
        assertEquals(1, store.writes)
    }

    @Test fun `поздний пинг не затирает повреждение или результат нового замера`() = runBlocking {
        val store = MemoryStore(gson.toJson(listOf(sub)))
        val cache = SubscriptionCache(store, key)
        val previous = cache.flow.first().single()
        val measured = sub.copy(servers = listOf(server.copy(ping = 25L)))
        for (json in listOf(gson.toJson(listOf(measured)), "[${gson.toJson(sub)},null]", "{")) {
            store.data.value = preferencesOf(key to json)
            cache.update { it.mergePings(previous, mapOf("first" to 90L)) }
            assertEquals(json, store.raw)
        }
        assertEquals(0, store.writes)
    }

    @Test fun `ошибка сессии и неверный результат обновления сохраняют исходный список`() = runBlocking {
        val json = gson.toJson(listOf(sub, trial))
        val store = MemoryStore(json)
        val cache = SubscriptionCache(store, key)
        var transformed = false
        val rejected = runCatching {
            cache.update(requireValid = true, checkOwner = { check(it[key] == null) }) {
                transformed = true
                emptyList()
            }
        }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertTrue(!transformed)
        val invalid = sub.copy(servers = listOf(server.copy(port = 0)))
        for (next in listOf(listOf(invalid), listOf(sub, sub))) {
            val failure = runCatching { cache.update { next } }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        }
        assertEquals(json, store.raw)
        assertEquals(0, store.writes)
    }
}
