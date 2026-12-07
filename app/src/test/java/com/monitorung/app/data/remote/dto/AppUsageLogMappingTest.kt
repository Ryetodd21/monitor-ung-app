package com.monitorung.app.data.remote.dto

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.monitorung.app.data.local.entity.AppUsageLogEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUsageLogMappingTest {

    private fun entity(
        total: Int = 120,
        social: Int = 40,
        game: Int = 30,
        other: Int = 50,
        unlocks: Int = 25,
        usedDuringClass: Boolean = true,
        scheduleId: String? = "sched-1",
    ) = AppUsageLogEntity(
        id = 42L,
        studentId = "stu-1",
        logDate = "2026-11-26",
        logTimestamp = 1_700_000_000_000L,
        totalScreenTimeMinutes = total,
        socialMediaTimeMinutes = social,
        gameTimeMinutes = game,
        otherAppTimeMinutes = other,
        unlockCount = unlocks,
        usedDuringClass = usedDuringClass,
        scheduleId = scheduleId,
    )

    @Test
    fun `clamps unlockCount and minutes to backend bounds`() {
        val dto = entity(
            total = 2000,
            social = 1600,
            game = -10,
            other = 1500,
            unlocks = 350,
        ).toSyncDto()

        assertEquals("usage:42", dto.clientId)
        assertEquals(1440, dto.totalScreenTimeMinutes)
        assertEquals(1440, dto.socialMediaTimeMinutes)
        assertEquals(0, dto.gameTimeMinutes)
        assertEquals(1440, dto.otherAppTimeMinutes)
        assertEquals(200, dto.unlockCount)
    }

    @Test
    fun `clamps negative total and component minutes to zero`() {
        val dto = entity(
            total = -5,
            social = 20,
            game = 10,
            other = 5,
            unlocks = -3,
            usedDuringClass = false,
            scheduleId = null,
        ).toSyncDto()

        assertEquals(0, dto.totalScreenTimeMinutes)
        assertEquals(0, dto.socialMediaTimeMinutes)
        assertEquals(0, dto.gameTimeMinutes)
        assertEquals(0, dto.otherAppTimeMinutes)
        assertEquals(0, dto.unlockCount)
        assertFalse(dto.usedDuringClass)
        assertNull(dto.scheduleId)
    }

    @Test
    fun `preserves valid in-range values`() {
        val dto = entity().toSyncDto()

        assertEquals(120, dto.totalScreenTimeMinutes)
        assertEquals(40, dto.socialMediaTimeMinutes)
        assertEquals(30, dto.gameTimeMinutes)
        assertEquals(50, dto.otherAppTimeMinutes)
        assertEquals(25, dto.unlockCount)
        assertTrue(dto.usedDuringClass)
        assertEquals("sched-1", dto.scheduleId)
    }

    @Test
    fun `mqttPayload uses explicit snake_case keys immune to R8 field renaming`() {
        val json = Gson().toJson(entity(unlocks = 350).toSyncDto().toMqttPayload("dev-99"))
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals("2026-11-26", obj["log_date"].asString)
        assertEquals(120L, obj["total_screen_time_minutes"].asLong)
        assertEquals(40L, obj["social_media_time_minutes"].asLong)
        assertEquals(30L, obj["game_time_minutes"].asLong)
        assertEquals(50L, obj["other_app_time_minutes"].asLong)
        assertEquals(200L, obj["unlock_count"].asLong)
        assertTrue(obj["used_during_class"].asBoolean)
        assertEquals("dev-99", obj["device_id"].asString)
        assertEquals("sched-1", obj["schedule_id"].asString)
    }
}
