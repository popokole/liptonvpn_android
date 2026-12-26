package com.lipton.vpn.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TunnelProbeTest {
    private val dispatcher = Dispatcher()
    private val requests = mutableListOf<Request>()

    @After fun closeDispatcher() {
        dispatcher.executorService.shutdown()
    }

    // Перехватываем запрос до DNS и открытия сокета.
    private fun fake(handler: Interceptor.Chain.() -> Response) = TunnelProbe(
        OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor { chain ->
            requests += chain.request()
            chain.handler()
        }.build()
    )

    private fun Interceptor.Chain.reply(code: Int, bytes: Int = 0) = Response.Builder()
        .request(request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(ByteArray(bytes).toResponseBody())
        .build()

    @Test fun invalidPortsNeverSendRequests() = runBlocking {
        val probe = fake { reply(204) }
        for (port in listOf(-1, 0, 65536)) assertFalse(probe.check(port))
        assertTrue(requests.isEmpty())
    }

    @Test fun quickCheckRejectsRedirectAndOrdinaryPage() = runBlocking {
        val probe = fake { reply(if (requests.size == 1) 302 else 200, 16_384) }
        assertFalse(probe.check(10809))
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.url.isHttps && it.url.encodedPath == "/generate_204" })
    }

    @Test fun transferCanConfirmTunnelWhenBothStatusHostsFail() = runBlocking {
        val probe = fake { if (requests.size <= 2) reply(503) else reply(200, 16_384) }
        assertTrue(probe.check(10809, includeBody = true))
        assertEquals(3, requests.size)
    }

    @Test fun portalOrIncorrectRangeCannotPassAsAFile() = runBlocking {
        val probe = fake {
            when (requests.size) {
                1 -> reply(204)
                2 -> reply(200, 16_384).newBuilder().header("Content-Type", "text/html").build()
                else -> reply(206, 16_384).newBuilder().header("Content-Range", "bytes 5-16388/90000").build()
            }
        }
        assertFalse(probe.check(10809, includeBody = true))
    }

    @Test fun quickCheckStopsAtFirst204() = runBlocking {
        assertTrue(fake { reply(204) }.check(10809))
        assertEquals(1, requests.size)
    }

    @Test fun downloadStopsAt16KiBAndClosesStreamWithoutContentLength() = runBlocking {
        var closed = false
        val source = object : ForwardingSource(Buffer().write(ByteArray(16_384))) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                if (count < 0) throw IOException("Лишнее чтение")
                return count
            }

            override fun close() {
                closed = true
                super.close()
            }
        }
        val probe = fake {
            if (requests.size == 1) reply(204)
            else reply(200).newBuilder().body(source.buffer().asResponseBody()).build()
        }
        assertTrue(probe.check(10809, includeBody = true))
        assertTrue(closed)
        assertEquals(2, requests.size)
    }

    @Test fun eachStageHasItsOwnFallback() = runBlocking {
        val probe = fake {
            when (requests.size) {
                1 -> throw IOException("offline")
                2 -> reply(204)
                3 -> reply(200, 16_383)
                else -> reply(206, 16_384).newBuilder().header("Content-Range", "bytes 0-16383/90000").build()
            }
        }
        assertTrue(probe.check(10809, includeBody = true))
        assertEquals(4, requests.map { it.url.host }.distinct().size)
        assertTrue(requests.all { it.url.isHttps })
        assertEquals("https://speed.cloudflare.com/__down?bytes=16384", requests[2].url.toString())
        assertEquals("bytes=0-16383", requests[3].header("Range"))
    }

    @Test fun shortBodyAndLargeErrorPageBothFail() = runBlocking {
        val probe = fake {
            when (requests.size) {
                1 -> reply(204)
                2 -> reply(200, 16_383)
                else -> reply(503, 16_384)
            }
        }
        assertFalse(probe.check(10809, includeBody = true))
        assertEquals(3, requests.size)
    }

    @Test fun cancellationStopsActiveCallWithoutFallback() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val probe = fake {
            started.complete(call())
            release.await(3, TimeUnit.SECONDS)
            reply(204)
        }
        val job = launch { probe.check(10809) }
        try {
            val call = withTimeout(2_000L) { started.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
            assertEquals(1, requests.size)
        } finally {
            release.countDown()
        }
    }
}
