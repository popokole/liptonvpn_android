package com.lipton.vpn.data

import com.google.gson.JsonParser
import com.lipton.vpn.BuildConfig
import com.lipton.vpn.data.model.Server
import com.lipton.vpn.data.model.Subscription
import com.lipton.vpn.data.model.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal fun List<Subscription>.baseForAddition(normalizedUrl: String, isTrial: Boolean): List<Subscription> {
    if (any { normalizeSubscriptionUrl(it.url) == normalizedUrl }) throw Exception("Такая подписка уже добавлена")
    if (!isTrial && any { !it.isTrial }) {
        throw Exception("Уже есть активная подписка. Удалите её перед добавлением новой.")
    }
    return if (isTrial) this else emptyList()
}

// Пинг не меняет версию подписки. Обновление меняет её даже в ту же миллисекунду.
private fun Subscription.sameRevisionAs(previous: Subscription): Boolean =
    id == previous.id && url == previous.url && addedAt == previous.addedAt && lastUpdated == previous.lastUpdated

internal fun List<Subscription>.replaceIfUnchanged(
    previous: List<Subscription>, replacement: Subscription,
): List<Subscription> {
    if (size != previous.size || indices.any { !this[it].sameRevisionAs(previous[it]) }) return this
    return listOf(replacement)
}

internal fun List<Subscription>.mergeRefresh(
    previous: Subscription, servers: List<Server>, userInfo: UserInfo, now: Long,
): List<Subscription> = map { current ->
    if (!current.sameRevisionAs(previous)) return@map current

    val byId = current.servers.associateBy { it.id }
    val refreshed = reuseServerIds(current.servers, servers).map { fresh ->
        // Пока загружалась подписка, мог завершиться замер для того же профиля.
        val old = byId[fresh.id]
        if (old != null && old.copy(ping = fresh.ping) == fresh) old else fresh
    }
    current.copy(
        url = normalizeSubscriptionUrl(current.url),
        servers = refreshed,
        userInfo = userInfo,
        lastUpdated = maxOf(now, current.lastUpdated + 1),
    )
}

internal fun List<Subscription>.mergePings(
    previous: Subscription, pings: Map<String, Long?>,
): List<Subscription> {
    val measured = previous.servers.groupBy { it.id }
    return map { current ->
        if (current.id != previous.id || current.addedAt != previous.addedAt ||
            normalizeSubscriptionUrl(current.url) != normalizeSubscriptionUrl(previous.url)
        ) return@map current

        current.copy(servers = current.servers.map { server ->
            // Сравниваем весь профиль, включая прежний пинг, чтобы не затереть новый замер.
            if (server.id in pings && measured[server.id]?.singleOrNull() == server) {
                server.copy(ping = pings[server.id])
            } else server
        })
    }
}

class SubscriptionManager(private val settings: SettingsManager) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // ─── Validation ───────────────────────────────────────────────────────────

    fun validateUrl(url: String) = validateSubscriptionUrl(url)

    // ─── Fetch ────────────────────────────────────────────────────────────────

    suspend fun fetchAndParse(url: String): Pair<List<Server>, UserInfo> = withContext(Dispatchers.IO) {
        val hwid = settings.getHwid()
        val appVersion = BuildConfig.VERSION_NAME
        val request = Request.Builder()
            .url(normalizeSubscriptionUrl(url))
            .header("User-Agent", "LiptonVPN/$appVersion (Android; ${android.os.Build.MODEL})")
            .header("X-App-Name", "LiptonVPN")
            .header("X-App-Version", appVersion)
            .header("Accept", "text/plain, application/octet-stream;q=0.9")
            .header("X-Hwid", hwid)
            .header("X-Device-OS", "Android")
            .header("X-Ver-OS", android.os.Build.VERSION.RELEASE)
            .header("X-Device-Model", android.os.Build.MODEL)
            .build()

        val response = try {
            client.newCall(request).execute()
        } catch (e: UnknownHostException) {
            throw Exception("Нет подключения к интернету")
        } catch (e: SocketTimeoutException) {
            throw Exception("Сервер не отвечает — проверьте интернет")
        } catch (e: javax.net.ssl.SSLException) {
            throw Exception("Ошибка SSL — проверьте дату и время на устройстве")
        } catch (e: IOException) {
            throw Exception("Ошибка сети — проверьте подключение к интернету")
        }

        response.use {
            if (!response.isSuccessful) {
                throw Exception(when (response.code) {
                    401, 403 -> "Подписка недействительна (${response.code})"
                    404      -> "Подписка не найдена — проверьте ссылку"
                    429      -> "Слишком много запросов — подождите немного"
                    in 500..599 -> "Ошибка сервера (${response.code}) — попробуйте позже"
                    else     -> "Ошибка сервера (${response.code})"
                })
            }

            val userInfo = parseUserInfo(response.header("subscription-userinfo") ?: "")
            val body = response.body?.string() ?: throw Exception("Пустой ответ от сервера")
            SubscriptionParser.parseServers(body, response.header("Content-Type")) to userInfo
        }
    }

    // ─── Subscription CRUD ────────────────────────────────────────────────────

    suspend fun add(url: String, isTrial: Boolean = false): Subscription {
        val session = settings.getAuthTokens()?.sessionId
        val normalized = normalizeSubscriptionUrl(url)
        validateUrl(url)
        settings.getSubscriptions().baseForAddition(normalized, isTrial)

        val (servers, userInfo) = fetchAndParse(normalized)
        val resolvedUserInfo = if (isTrial && userInfo.expire == 0L) {
            userInfo.copy(expire = System.currentTimeMillis() / 1000L + 3600L)
        } else userInfo
        val sub = Subscription(
            id       = UUID.randomUUID().toString(),
            name     = if (isTrial) "Пробный доступ" else "Подписка",
            url      = normalized,
            isTrial  = isTrial,
            servers  = servers,
            userInfo = resolvedUserInfo,
        )
        // Повторяем проверку в момент записи: за время запроса список мог измениться.
        settings.updateSubscriptionsForSession(session) { it.baseForAddition(normalized, isTrial) + sub }
        return sub
    }

    suspend fun refresh(subId: String) {
        val sub = settings.getSubscriptions().find { it.id == subId } ?: return
        val (servers, userInfo) = fetchAndParse(sub.url)
        settings.updateSubscriptions { it.mergeRefresh(sub, servers, userInfo, System.currentTimeMillis()) }
    }

    suspend fun remove(subId: String) {
        settings.updateSubscriptions { current -> current.filterNot { it.id == subId } }
    }

    private suspend fun saveReplacement(
        existing: List<Subscription>, sub: Subscription, sessionId: String?,
    ): Boolean {
        val saved = settings.updateSubscriptionsForSession(sessionId) { it.replaceIfUnchanged(existing, sub) }
        return saved.singleOrNull()?.id == sub.id
    }

    // Подписка из аккаунта (liptonone.online): держим ровно одну подписку,
    // совпадающую с subscription_url. Если уже есть — просто обновляем серверы,
    // сохраняя id/выбор. Иначе заменяем список на эту единственную подписку.
    suspend fun syncFromAccount(url: String, session: String) {
        val u = normalizeSubscriptionUrl(url)
        validateUrl(u)
        if (settings.getAuthTokens()?.sessionId != session) return
        val existing = settings.getSubscriptions()
        val match = existing.find { !it.isTrial && normalizeSubscriptionUrl(it.url) == u }
        val (servers, userInfo) = fetchAndParse(u)
        if (settings.getAuthTokens()?.sessionId != session) return
        if (match != null) {
            settings.updateSubscriptionsForSession(session) { current ->
                current.mergeRefresh(match, servers, userInfo, System.currentTimeMillis()).map {
                    if (it.id == match.id && it.url == u) it.copy(managed = true) else it
                }
            }
            return
        }
        val sub = Subscription(
            id       = UUID.randomUUID().toString(),
            name     = "Подписка",
            url      = u,
            isTrial  = false,
            managed  = true,
            servers  = servers,
            userInfo = userInfo,
        )
        check(saveReplacement(existing, sub, session)) { "Подписки изменились. Обновите список серверов." }
    }

    // ─── Пробный доступ из API (гостевой / «15 минут в день») ─────────────────

    /**
     * Подписка из ответа нашего API (POST /guest/trial, /me/daily-trial): пробная,
     * со сроком [expiresAtMs]. Заменяет список целиком: пробный доступ дают только
     * без действующей подписки, а кэш истёкшей лишь путал бы выбор сервера.
     * Ссылку выдал наш бэкенд, поэтому домен не ограничиваем — только https.
     */
    suspend fun addTrialFromApi(url: String, expiresAtMs: Long, name: String): Subscription {
        val u = normalizeSubscriptionUrl(url)
        val parsed = runCatching { java.net.URL(u) }.getOrNull()
        if (parsed == null || parsed.protocol != "https") throw IllegalArgumentException("Неверная ссылка пробного доступа")
        val session = settings.getAuthTokens()?.sessionId
        val existing = settings.getSubscriptions()
        check(existing.none { !it.isTrial && (it.userInfo.expire == 0L || it.userInfo.expire * 1000L > System.currentTimeMillis()) }) {
            "Уже есть действующая подписка"
        }
        val (servers, userInfo) = fetchAndParse(u)
        val sub = Subscription(
            id       = UUID.randomUUID().toString(),
            name     = name,
            url      = u,
            isTrial  = true,
            servers  = servers,
            userInfo = userInfo.copy(expire = expiresAtMs / 1000L),
        )
        check(settings.getAuthTokens()?.sessionId == session && saveReplacement(existing, sub, session)) {
            "Подписки изменились. Попробуйте ещё раз"
        }
        return sub
    }

    // ─── Ping ─────────────────────────────────────────────────────────────────

    suspend fun pingAll(subId: String) = withContext<Unit>(Dispatchers.IO) {
        val sub = settings.getSubscriptions().find { it.id == subId } ?: return@withContext
        val pings = measureServers(sub.servers) { s -> measurePing(s.address, s.port) }
        settings.updateSubscriptions { it.mergePings(sub, pings) }
    }

    private fun measurePing(host: String, port: Int): Long? {
        return try {
            val start = System.currentTimeMillis()
            Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress(host, port), 3000)
            }
            PingCalibration.shown(System.currentTimeMillis() - start)
        } catch (e: Exception) {
            null
        }
    }

    // ─── Parsers ──────────────────────────────────────────────────────────────

    private fun parseUserInfo(raw: String): UserInfo {
        val map = raw.split(";").associate { part ->
            val (k, v) = part.trim().split("=").let {
                it.getOrElse(0) { "" } to it.getOrElse(1) { "0" }
            }
            k.trim() to v.trim().toLongOrNull()
        }
        return UserInfo(
            upload   = map["upload"]   ?: 0,
            download = map["download"] ?: 0,
            total    = map["total"]    ?: 0,
            expire   = map["expire"]   ?: 0,
        )
    }
}

internal object SubscriptionParser {
    private val markup = Regex("""<\s*[!?/a-zA-Z]""")
    private val uuid = Regex("""(?i)(?:[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})""")

    fun parseServers(raw: String, contentType: String? = null): List<Server> {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
        val content = decodeContent(raw)
        require(mime != "text/html" && mime != "application/xhtml+xml" && !markup.containsMatchIn(content)) {
            "Вместо подписки сервер вернул веб-страницу"
        }
        val servers = content.lineSequence().mapNotNull { parseUri(it.trim()) }.toList()
        require(servers.isNotEmpty()) { "В подписке нет серверов — обратитесь в поддержку" }
        return servers
    }

    private fun decodeContent(raw: String): String {
        val text = raw.trim().removePrefix("\uFEFF").trimStart()
        if ("://" in text) return text
        return text.decodeBase64()?.utf8()?.removePrefix("\uFEFF") ?: text
    }

    private fun parseUri(line: String): Server? {
        // Пропускаем чужие протоколы, но не заменяем кэш частью повреждённой подписки.
        val server = when {
            line.startsWith("vless://")  -> parseVless(line)
            line.startsWith("vmess://")  -> parseVmess(line)
            line.startsWith("trojan://") -> parseTrojan(line)
            else -> return null
        }
        return requireNotNull(server) { "В подписке неверные данные сервера" }
    }

    private fun parseUuid(value: String?): String {
        require(value != null && uuid.matches(value))
        return value
    }

    private fun parsePort(uri: java.net.URI): Int {
        // URI.port возвращает -1 и при отсутствии порта, и при пустом порте после двоеточия.
        val endpoint = uri.rawAuthority.substringAfterLast('@').substringAfterLast(']')
        return parsePort(if (':' in endpoint) endpoint.substringAfter(':') else null)
    }

    private fun parsePort(raw: String?): Int {
        if (raw == null) return 443
        require(raw.isNotEmpty() && raw.all { it in '0'..'9' })
        return raw.toInt().also { require(it in 1..65535) }
    }

    // Splits "key=val=with=equals" on the FIRST '=' only, then URL-decodes the value.
    // Using split("=") would corrupt base64 values (e.g. Reality pbk with '=' padding).
    private fun parseQueryParams(rawQuery: String?): Map<String, String> =
        (rawQuery ?: "").split("&").filter { it.isNotEmpty() }.associate { param ->
            val eq = param.indexOf('=')
            if (eq < 0) param to ""
            else {
                val key = param.substring(0, eq)
                val raw = param.substring(eq + 1)
                key to try { java.net.URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
            }
        }

    private fun parseVless(uri: String): Server? = runCatching {
        // Extract remark from fragment manually — java.net.URI throws on unencoded
        // special chars (spaces, CJK, emoji) that VPN panels put in remarks.
        val hashIdx = uri.lastIndexOf('#')
        val cleanUri = if (hashIdx >= 0) uri.substring(0, hashIdx) else uri
        val remark = if (hashIdx >= 0)
            try { java.net.URLDecoder.decode(uri.substring(hashIdx + 1), "UTF-8") }
            catch (_: Exception) { uri.substring(hashIdx + 1) }
        else ""

        val u = java.net.URI(cleanUri)
        val params = parseQueryParams(u.rawQuery)
        val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val network = params["type"] ?: "tcp"
        val security = params["security"] ?: "none"
        val xhttpExtra = if (network == "xhttp" || network == "splithttp") {
            params["extra"]?.let { raw ->
                runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            }
        } else null
        val mode = params["mode"]?.ifBlank { null }
            ?: xhttpExtra?.get("mode")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        Server(
            protocol    = "vless",
            address     = host,
            port        = parsePort(u),
            uuid        = parseUuid(u.userInfo),
            remark      = remark.ifBlank { host },
            network     = network,
            security    = security,
            flow        = params["flow"] ?: "",
            sni         = params["sni"] ?: host,
            pbk         = params["pbk"] ?: "",
            sid         = params["sid"] ?: "",
            spx         = params["spx"]?.takeIf { security == "reality" && it.isNotBlank() },
            fp          = params["fp"] ?: "chrome",
            path        = params["path"] ?: "/",
            host        = params["host"] ?: "",
            alpn        = params["alpn"] ?: "",
            serviceName = params["serviceName"] ?: "",
            authority   = params["authority"]?.takeIf { network == "grpc" && it.isNotBlank() },
            mode        = mode,
            headerType  = params["headerType"]?.ifBlank { null },
            xhttpExtra  = xhttpExtra,
        )
    }.getOrNull()

    private fun parseVmess(uri: String): Server? = runCatching {
        val json = uri.removePrefix("vmess://").decodeBase64()?.utf8() ?: return null
        val obj = JsonParser.parseString(json).asJsonObject
        val address = obj["add"]?.asJsonPrimitive?.takeIf { it.isString }?.asString ?: return null
        val host = when {
            address.startsWith('[') -> address
            ':' in address -> "[$address]"
            else -> java.net.IDN.toASCII(address, java.net.IDN.USE_STD3_ASCII_RULES)
        }
        require(host.isNotBlank() && java.net.URI("vpn://$host").host == host)
        val network = obj["net"]?.asString ?: "tcp"
        val grpc = network == "grpc"
        fun text(key: String) = obj[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.takeIf { it.isNotBlank() }
        val alpn = obj["alpn"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.joinToString(",") { it.asString } ?: text("alpn").orEmpty()
        // В ссылках VMess для gRPC имя сервиса, authority и режим также передают через path, host и type.
        val serviceName = if (grpc) text("serviceName") ?: text("path") else null
        val authority = if (grpc) text("authority") ?: text("host") else null
        val mode = if (grpc) text("mode") ?: text("type")?.takeIf { it == "multi" } else null
        Server(
            protocol  = "vmess",
            address   = address,
            port      = parsePort(obj["port"]?.asJsonPrimitive?.asString),
            uuid      = parseUuid(obj["id"]?.asJsonPrimitive?.takeIf { it.isString }?.asString),
            remark    = obj["ps"]?.asString ?: address,
            network   = network,
            security  = obj["tls"]?.asString ?: "none",
            sni       = obj["sni"]?.asString ?: address,
            path      = obj["path"]?.asString ?: "/",
            host      = obj["host"]?.asString ?: "",
            alpn      = alpn,
            serviceName = serviceName.orEmpty(),
            authority = authority,
            mode      = mode,
            alterId   = obj["aid"]?.asString?.toIntOrNull() ?: 0,
            cipher    = obj["scy"]?.asString ?: "auto",
        )
    }.getOrNull()

    private fun parseTrojan(uri: String): Server? = runCatching {
        val hashIdx = uri.lastIndexOf('#')
        val cleanUri = if (hashIdx >= 0) uri.substring(0, hashIdx) else uri
        val remark = if (hashIdx >= 0)
            try { java.net.URLDecoder.decode(uri.substring(hashIdx + 1), "UTF-8") }
            catch (_: Exception) { uri.substring(hashIdx + 1) }
        else ""

        val u = java.net.URI(cleanUri)
        val params = parseQueryParams(u.rawQuery)
        val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val password = u.userInfo ?: return@runCatching null
        require(password.isNotBlank() && password.none { it.isISOControl() || it == '\uFFFD' })
        val network = params["type"] ?: "tcp"

        Server(
            protocol   = "trojan",
            address    = host,
            port       = parsePort(u),
            password   = password,
            remark     = remark.ifBlank { host },
            network    = network,
            security   = params["security"] ?: "tls",
            sni        = params["sni"] ?: host,
            fp         = params["fp"] ?: "chrome",
            path       = params["path"] ?: "/",
            host       = params["host"] ?: "",
            alpn       = params["alpn"] ?: "",
            serviceName = params["serviceName"] ?: "",
            authority  = params["authority"]?.takeIf { network == "grpc" && it.isNotBlank() },
            mode       = params["mode"]?.ifBlank { null },
            headerType = params["headerType"]?.ifBlank { null },
        )
    }.getOrNull()
}
