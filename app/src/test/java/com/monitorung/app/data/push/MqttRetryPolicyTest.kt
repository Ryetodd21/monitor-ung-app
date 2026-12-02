package com.monitorung.app.data.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttRetryPolicyTest {
    @Test fun `fallback starts on fourth attempt even with intervening waits`() {
        val retry = MqttRetryPolicy()
        val fallback = "ssl://fallback.invalid"
        repeat(3) {
            retry.nextDelayMillis()
            assertFalse(retry.useFallback(fallback))
            retry.primaryFailed()
        }
        assertTrue(retry.useFallback(fallback))
        assertFalse(retry.useFallback(""))
        retry.nextDelayMillis()
        assertTrue(retry.useFallback(fallback))
        retry.connected()
        assertFalse(retry.useFallback(fallback))
        retry.primaryFailed()
        assertFalse(retry.useFallback(fallback))
    }

    @Test fun `backoff advances once per wait and resets on success`() {
        val retry = MqttRetryPolicy()
        val delays = List(6) {
            retry.primaryFailed()
            retry.nextDelayMillis()
        }
        assertEquals(listOf(2000L, 4000L, 8000L, 15000L, 30000L, 30000L), delays)
        retry.connected()
        assertEquals(2000L, retry.nextDelayMillis())
    }

    @Test fun `fallback failure alternates back to primary`() {
        val retry = MqttRetryPolicy()
        val fallback = "ssl://fallback.invalid"
        repeat(3) { retry.primaryFailed() }
        assertTrue(retry.useFallback(fallback))
        retry.fallbackFailed()
        assertFalse(retry.useFallback(fallback))
        retry.primaryFailed()
        assertTrue(retry.useFallback(fallback))
    }
}
