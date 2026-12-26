package com.lipton.vpn.data

import java.net.URI
import java.net.URISyntaxException

private const val SUBSCRIPTION_DOMAIN = "api.diskparington.online"
private val LEGACY_SUBSCRIPTION_DOMAINS = listOf(
    "api.onlinemeetgb.online", "api.videoload.tech", "sub.popokole.online",
)
val SUBSCRIPTION_DOMAINS = listOf(SUBSCRIPTION_DOMAIN) + LEGACY_SUBSCRIPTION_DOMAINS

private fun parseSubscriptionUrl(url: String): URI? {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return null
    }

    // Сверяем адрес целиком, чтобы исключить логин, пароль и нестандартный порт.
    val authority = uri.rawAuthority?.lowercase() ?: return null
    val allowed = when (uri.scheme?.lowercase()) {
        "https", "liptonvpn" -> authority.removeSuffix(":443") in SUBSCRIPTION_DOMAINS
        "http" -> authority.removeSuffix(":80") in LEGACY_SUBSCRIPTION_DOMAINS
        else -> false
    }
    return if (allowed) uri else null
}

internal fun normalizeSubscriptionUrl(url: String): String {
    val uri = parseSubscriptionUrl(url) ?: return url
    return buildString {
        append("https://").append(SUBSCRIPTION_DOMAIN).append(uri.rawPath)
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }
}

internal fun validateSubscriptionUrl(url: String) {
    require(parseSubscriptionUrl(url) != null) { "Неверная ссылка на подписку" }
}
