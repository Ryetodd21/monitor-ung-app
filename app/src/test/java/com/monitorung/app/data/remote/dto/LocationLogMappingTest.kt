package com.monitorung.app.data.remote.dto

import com.monitorung.app.data.local.entity.LocationLogEntity
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class LocationLogMappingTest {
    // 00:15 WITA, still 23:15 on the previous date in WIB.
    private val instant = Instant.parse("2026-11-19T16:15:00.123Z")

    private fun pending(recordedAt: String) = LocationLogEntity(
        id = 42, studentId = "test", recordedAt = recordedAt, logTimestamp = instant.toEpochMilli(),
        isOnCampus = true, matchesSchedule = true,
    )

    @Test fun `same fix at WITA midnight boundary has one UTC wire value in either device zone`() {
        val original = TimeZone.getDefault()
        try {
            for (zone in listOf("Asia/Jakarta", "Asia/Makassar")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val row = pending(locationRecordedAt(instant.toEpochMilli()))
                assertEquals("2026-11-19T16:15:00.123Z", row.recordedAt)
                assertEquals(row.recordedAt, row.toDto().recordedAt)
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test fun `pre-upgrade retry preserves original HTTP dedup timestamp and ACK id`() {
        val legacyWib = "2026-11-19T23:15:00"
        val retry = pending(legacyWib).toDto()
        assertEquals(legacyWib, retry.recordedAt)
        assertEquals("location:42", retry.clientId)
    }
}
