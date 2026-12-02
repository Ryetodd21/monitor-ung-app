package com.monitorung.app.data.push

import com.monitorung.app.util.AppConstants

/** One instance per connection loop. Waiting for config or backoff is not a failed connection. */
internal class MqttRetryPolicy {
    private var primaryFailures = 0
    private var delayIndex = 0

    fun useFallback(fallbackUrl: String) = primaryFailures >= PRIMARY_FAILURE_THRESHOLD && fallbackUrl.isNotBlank()

    fun primaryFailed() {
        primaryFailures = (primaryFailures + 1).coerceAtMost(PRIMARY_FAILURE_THRESHOLD)
    }

    /** Step back one failure so the next attempt tries primary again instead of sticking on a dead fallback. */
    fun fallbackFailed() {
        primaryFailures = (PRIMARY_FAILURE_THRESHOLD - 1).coerceAtLeast(0)
    }

    fun connected() {
        primaryFailures = 0
        delayIndex = 0
    }

    fun nextDelayMillis(): Long {
        val steps = AppConstants.MQTT_BACKOFF_SECONDS
        val millis = steps[delayIndex] * 1000L
        delayIndex = (delayIndex + 1).coerceAtMost(steps.lastIndex)
        return millis
    }

    private companion object {
        const val PRIMARY_FAILURE_THRESHOLD = 3
    }
}
