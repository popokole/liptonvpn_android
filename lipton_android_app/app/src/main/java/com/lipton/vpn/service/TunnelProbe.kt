package com.lipton.vpn.service

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal class TunnelProbe(private val baseClient: OkHttpClient = OkHttpClient()) {

    private companion object {
        const val ATTEMPT_MS = 2_500L
        const val BODY_BYTES = 16_384L

        fun request(url: String) = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept-Encoding", "identity")

        val statusRequests = listOf(
            request("https://connectivitycheck.gstatic.com/generate_204").build(),
            request("https://cp.cloudflare.com/generate_204").build(),
        )
        val bodyRequests = listOf(
            request("https://speed.cloudflare.com/__down?bytes=$BODY_BYTES").build(),
            request("https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js")
                .header("Range", "bytes=0-${BODY_BYTES - 1}").build(),
        )
    }

    suspend fun check(httpPort: Int, includeBody: Boolean = false): Boolean {
        if (httpPort !in 1..65535) return false
        val timeout = ATTEMPT_MS * (if (includeBody) 4 else 2)
        return withTimeoutOrNull(timeout) {
            // Приложение исключено из TUN. Каждый раз открываем новый CONNECT через Xray.
            val client = baseClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort)))
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .protocols(listOf(Protocol.HTTP_1_1))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(ATTEMPT_MS, TimeUnit.MILLISECONDS)
                .connectTimeout(ATTEMPT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(ATTEMPT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(ATTEMPT_MS, TimeUnit.MILLISECONDS)
                .build()

            val connected = statusRequests.any { request ->
                client.probe(request) { it.code == 204 }
            }
            // A filtered connectivity-check hostname alone must not reject a
            // working VPN. An end-to-end file transfer is the stronger test.
            if (!includeBody) return@withTimeoutOrNull connected
            bodyRequests.any { request ->
                client.probe(request) {
                    val partial = it.code == 206 && request.header("Range") != null &&
                        it.header("Content-Range")?.startsWith("bytes 0-${BODY_BYTES - 1}/") == true
                    (it.code == 200 || partial) &&
                        it.header("Content-Type")?.contains("text/html", ignoreCase = true) != true &&
                        it.body?.source()?.request(BODY_BYTES) == true
                }
            }
        } ?: false
    }

    private suspend fun OkHttpClient.probe(request: Request, accepts: (Response) -> Boolean): Boolean =
        withTimeoutOrNull(ATTEMPT_MS) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val call = newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resume(false)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val ok = try {
                            response.use(accepts)
                        } catch (_: IOException) {
                            false
                        }
                        continuation.resume(ok)
                    }
                })
            }
        } ?: false
}
