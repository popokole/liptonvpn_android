package com.lipton.vpn.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StartupRouteTest {
    @Test fun startupDoesNotRebuildTunnelAfterLateRouteCallback() = runBlocking {
        var route = 4L
        var hits = 0
        val verified = verifyStartupRoute({ route }) {
            if (++hits == 1) route++
            true
        }
        assertEquals(2, hits)
        assertEquals(5L, verified)
    }

    @Test fun lostRouteNeverPublishesOldSuccess() {
        var route: Long? = 10L
        assertThrows(RouteChanged::class.java) {
            runBlocking { verifyStartupRoute({ route }) { route = null; true } }
        }
    }

    @Test fun movingRouteHasBoundedRetries() {
        var route = 1L
        assertThrows(RouteChanged::class.java) {
            runBlocking { verifyStartupRoute({ route }) { route++; false } }
        }
        assertEquals(3L, route)
    }

    @Test fun badKeyOnStableRouteStillFailsImmediately() {
        var hits = 0
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { verifyStartupRoute({ 1L }) { hits++; false } }
        }
        assertEquals("VPN traffic timeout", error.message)
        assertEquals(1, hits)
    }
}
