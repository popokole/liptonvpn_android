package com.lipton.vpn.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lipton.vpn.data.ApiClient.ApiException
import com.lipton.vpn.data.ApiClient.Resp
import com.lipton.vpn.data.SettingsManager.AuthTokenStore
import com.lipton.vpn.data.SettingsManager.AuthTokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthRefreshTest {
    private class MemoryStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        private val mutex = Mutex()
        var afterWrite: (suspend () -> Unit)? = null

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val committed = mutex.withLock {
                val before = data.value
                val next = transform(before)
                if (before == next) return next
                data.value = next
                next
            }
            afterWrite?.let { action ->
                afterWrite = null
                action()
            }
            return committed
        }
    }

    private val store = MemoryStore()
    private val tokens = AuthTokenStore(store)
    private val first = AuthTokens("a", "ra", 1L)
    private val second = AuthTokens("b", "rb", 2L)
    private val denied = Resp(401, "")
    private val refreshed = Resp(200, """{"access_token":"a2","refresh_token":"ra2"}""")
    private val ok = Resp(204, "")

    private suspend fun errorCode(block: suspend () -> Unit): String {
        try {
            block()
            error("Ожидалась ошибка API")
        } catch (e: ApiException) {
            return e.code
        }
    }

    @Test fun `ответ refresh после выхода не восстанавливает вход и не меняет новую сессию`() = runBlocking {
        val samePair = AuthTokens(first.access, first.refresh, first.expiresAt)
        for (replacement in listOf(null, second, samePair)) {
            for (response in listOf(refreshed, denied, Resp(400, ""))) {
                tokens.login(first)
                val pending = CompletableDeferred<Resp>()
                var refreshStarted = false
                val sent = mutableListOf<String?>()
                val api = ApiClient(tokens) { _, path, body, bearer ->
                    when (path) {
                        "/auth/refresh" -> {
                            assertEquals(mapOf("refresh_token" to first.refresh), body)
                            refreshStarted = true
                            pending.await()
                        }
                        "/auth/logout" -> ok
                        else -> { sent.add(bearer); denied }
                    }
                }
                val request = async(start = CoroutineStart.UNDISPATCHED) {
                    errorCode { api.revokeAllDevices() }
                }
                assertTrue(refreshStarted)
                api.logout()
                assertNull(tokens.get())
                if (replacement != null) tokens.login(replacement)
                pending.complete(response)

                assertEquals("session_changed", request.await())
                assertEquals(replacement, tokens.get())
                assertEquals(listOf("a"), sent)
            }
        }
    }

    @Test fun `поздний 401 не запускает refresh другой сессии`() = runBlocking {
        tokens.login(first)
        val api = ApiClient(tokens) { _, path, _, bearer ->
            assertEquals("/me/devices/revoke-all", path)
            assertEquals(first.access, bearer)
            tokens.login(second)
            denied
        }
        assertEquals("session_changed", errorCode { api.revokeAllDevices() })
        assertEquals(second, tokens.get())
    }

    @Test fun `между записью refresh и повтором сменился аккаунт`() = runBlocking {
        tokens.login(first)
        var requests = 0
        val api = ApiClient(tokens) { _, path, _, _ ->
            if (path == "/auth/refresh") {
                store.afterWrite = { tokens.login(second) }
                refreshed
            } else {
                requests++
                denied
            }
        }
        assertEquals("session_changed", errorCode { api.revokeAllDevices() })
        assertEquals(1, requests)
        assertEquals(second, tokens.get())
    }

    @Test fun `два одновременных 401 используют одну ротацию и один повтор на запрос`() = runBlocking {
        tokens.login(first)
        val pending = CompletableDeferred<Resp>()
        var refreshes = 0
        val sent = mutableListOf<String?>()
        val api = ApiClient(tokens) { _, path, _, bearer ->
            if (path == "/auth/refresh") {
                refreshes++
                pending.await()
            } else {
                sent.add(bearer)
                if (bearer == first.access) denied else ok
            }
        }
        val requests = List(2) { async(start = CoroutineStart.UNDISPATCHED) { api.revokeAllDevices() } }
        pending.complete(refreshed)
        requests.forEach { it.await() }

        assertEquals(1, refreshes)
        assertEquals(listOf("a", "a", "a2", "a2"), sent)
        assertEquals(first.sessionId, tokens.get()?.sessionId)
        assertEquals("ra2", tokens.get()?.refresh)
    }

    @Test fun `отставший refresh не меняет уже обновлённую пару того же входа`() = runBlocking {
        tokens.login(first)
        val rotated = first.copy(access = "a2", refresh = "ra2")
        assertTrue(AuthTokenStore(store).finishRefresh(first, rotated))
        assertFalse(tokens.finishRefresh(first, null))
        assertFalse(tokens.finishRefresh(first, first.copy(access = "a3")))
        assertEquals(rotated, tokens.get())
    }

    @Test fun `выход учитывает ротацию своей пары и сохраняет чужой вход`() = runBlocking {
        for (replacement in listOf(null, second)) {
            tokens.login(first)
            val api = ApiClient(tokens) { _, path, _, bearer ->
                assertEquals("/auth/logout", path)
                assertEquals(first.access, bearer)
                assertTrue(tokens.finishRefresh(first, first.copy(access = "a2")))
                if (replacement != null) tokens.login(replacement)
                ok
            }
            api.logout()
            assertEquals(replacement, tokens.get())
        }
    }

    @Test fun `отказ завершает только текущую сессию, временная ошибка её сохраняет`() = runBlocking {
        for (response in listOf(denied, Resp(400, ""), Resp(503, ""), Resp(200, """{"access_token":"a2"}"""), null)) {
            tokens.login(first)
            val api = ApiClient(tokens) { _, path, _, _ ->
                if (path != "/auth/refresh") denied else response ?: throw ApiException("Сеть", code = "network")
            }
            val invalid = response?.status == 400 || response?.status == 401
            assertEquals(if (invalid) "unauthorized" else "network", errorCode { api.revokeAllDevices() })
            assertEquals(if (invalid) null else first, tokens.get())
        }
    }

    @Test fun `каждый способ входа меняет ID сессии даже при совпадении токенов`() = runBlocking {
        val api = ApiClient(tokens) { _, _, _, _ -> refreshed }
        api.deviceExchange("test")
        val device = checkNotNull(tokens.get())
        api.emailVerify("test@example.invalid", "0000")
        val email = checkNotNull(tokens.get())
        assertTrue(api.tgPoll("test"))
        val telegram = checkNotNull(tokens.get())

        assertEquals(3, setOf(device.sessionId, email.sessionId, telegram.sessionId).size)
        assertFalse(tokens.replaceSession(device, null))
        assertFalse(tokens.replaceSession(email, null))
        assertEquals(telegram, tokens.get())
    }

    @Test fun `слияние аккаунтов не заменяет токены после нового входа`() = runBlocking {
        tokens.login(first)
        val api = ApiClient(tokens) { _, _, _, _ ->
            tokens.login(second)
            refreshed
        }
        assertEquals("session_changed", errorCode { api.changeEmail("test@example.invalid", "0000") })
        assertEquals(second, tokens.get())
    }

    @Test fun `сессия без ID до обновления приложения сохраняет возможность refresh`() = runBlocking {
        val legacy = AuthTokenStore(MemoryStore(preferencesOf(
            stringPreferencesKey("auth_access") to first.access,
            stringPreferencesKey("auth_refresh") to first.refresh,
        )))
        val original = checkNotNull(legacy.get())
        assertEquals(original, legacy.current(original))
        assertTrue(legacy.finishRefresh(original, original.copy(access = "a2")))
        assertEquals("a2", legacy.get()?.access)
        legacy.login(first)
        assertFalse(legacy.replaceSession(original, null))
        assertEquals(first, legacy.get())
    }
}
