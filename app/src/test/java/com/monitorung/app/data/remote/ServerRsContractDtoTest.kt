package com.monitorung.app.data.remote

import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import com.monitorung.app.data.local.entity.AppUsageLogEntity
import com.monitorung.app.data.remote.dto.*
import com.monitorung.app.di.NetworkModule
import com.monitorung.app.presentation.ui.screens.schedule.isManagedScheduleId
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class ServerRsContractDtoTest {

    private val gson = GsonBuilder()
        .serializeNulls()
        .setStrictness(Strictness.LENIENT)
        .create()

    @Test
    fun `server-rs JSON payloads deserialize cleanly into non-null Kotlin DTO fields`() {
        val login = gson.fromJson(
            """{"access_token":"at","refresh_token":"rt","token_type":"bearer","expires_in":1800,"student_id":"u-1","name":"Budi","email":"budi@ung.ac.id"}""",
            LoginResponse::class.java,
        )
        assertEquals("u-1", login.studentId)
        assertEquals(1800L, login.expiresIn)

        val refresh = gson.fromJson(
            """{"access_token":"at2","refresh_token":"rt2","token_type":"bearer"}""",
            RefreshTokenResponse::class.java,
        )
        assertEquals("rt2", refresh.refreshToken)

        val profile = gson.fromJson(
            """{"id":"u-1","username":"531424001","email":"budi@ung.ac.id","full_name":"Budi","jabatan":"","jurusan":"SI","fakultas_name":"Teknik","nip":"","phone":"","avatar_url":"","bio":"","role":"mahasiswa","is_active":true,"last_login":null,"created_at":"2026-12-01T00:00:00Z"}""",
            UserProfileDto::class.java,
        )
        assertNotNull(profile.jabatan)
        assertNotNull(profile.phone)
        assertNotNull(profile.avatarUrl)
        assertNotNull(profile.bio)
        assertEquals("SI", profile.jurusan)

        val campus = gson.fromJson(
            """{"campus_id":"c-1","campus_lat":-0.5436,"campus_lon":123.0618,"geofence_radius_meters":250,"mqtt_broker_url":"wss://mqtt.monitorterop.my.id/mqtt","mqtt_broker_url_fallback":"","campuses":[{"id":"c-1","name":"Kampus 1","latitude":-0.5436,"longitude":123.0618,"radius_meters":250},{"id":"c-4","name":"Kampus 4","latitude":0.556,"longitude":123.133,"radius_meters":400}]}""",
            CampusConfigDto::class.java,
        )
        assertEquals(2, campus.campuses?.size)
        assertEquals("c-4", campus.campuses?.get(1)?.id)
        assertEquals(400, campus.campuses?.get(1)?.radiusMeters)

        // Backward compat: older server omitting `campuses` field
        val legacyCampus = gson.fromJson(
            """{"campus_id":"c-1","campus_lat":-0.5436,"campus_lon":123.0618,"geofence_radius_meters":250,"mqtt_broker_url":"wss://mqtt.monitorterop.my.id/mqtt"}""",
            CampusConfigDto::class.java,
        )
        assertEquals(null, legacyCampus.campuses)

        val batch = gson.fromJson(
            """{"idempotency_key":"k-1","status":"processed","processed_count":2,"synced_client_ids":["usage:1","location:2"]}""",
            BatchLogResponse::class.java,
        )
        assertEquals(listOf("usage:1", "location:2"), batch.syncedClientIds)
    }

    @Test
    fun `parseApiErrorDetail extracts server-rs string and FastAPI validation array`() {
        val strResp = Response.error<Unit>(
            422,
            """{"detail":"Password minimal 8 karakter"}""".toResponseBody("application/json".toMediaType()),
        )
        assertEquals("Password minimal 8 karakter", parseApiErrorDetail(strResp))

        val arrResp = Response.error<Unit>(
            422,
            """{"detail":[{"loc":["body","start_time"],"msg":"format HH:MM"}]}""".toResponseBody("application/json".toMediaType()),
        )
        assertEquals("start_time: format HH:MM", parseApiErrorDetail(arrResp))
    }

    @Test
    fun `managed UUIDv5 schedules, metric clamping, and custom TLS pins follow contract`() {
        // UUIDv5 (version nibble = 5) vs UUIDv4 (version nibble = 4)
        assertTrue(isManagedScheduleId("550e8400-e29b-51d4-a716-446655440000"))
        assertFalse(isManagedScheduleId("550e8400-e29b-41d4-a716-446655440000"))
        assertFalse(isManagedScheduleId("not-a-uuid"))

        val clamped = AppUsageLogEntity(
            id = 7L,
            studentId = "u-1",
            logDate = "2026-12-02",
            logTimestamp = 1L,
            totalScreenTimeMinutes = 2000,
            socialMediaTimeMinutes = 1800,
            gameTimeMinutes = 1600,
            otherAppTimeMinutes = 1500,
            unlockCount = 350,
            usedDuringClass = true,
            scheduleId = "sched-1",
            syncStatus = "PENDING",
        ).toSyncDto()
        assertEquals(1440, clamped.totalScreenTimeMinutes)
        assertEquals(200, clamped.unlockCount)

        val customPinner = NetworkModule.buildCertificatePinner(
            primary = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            backup = "",
        )
        assertEquals(1, customPinner.pins.size)
        // Pin kosong mematikan pinning tanpa menyuntik ulang pin bawaan.
        assertEquals(0, NetworkModule.buildCertificatePinner(primary = "", backup = "").pins.size)

        // Deserialisasi array geofence tanpa TypeToken (aman dari R8 Signature stripping).
        val parsedCampuses = gson.fromJson(
            """[{"id":"c-1","name":"Kampus 1","latitude":-0.5436,"longitude":123.0618,"radius_meters":250}]""",
            Array<CampusGeofenceDto>::class.java,
        )?.toList()
        assertEquals(1, parsedCampuses?.size)
        assertEquals("c-1", parsedCampuses?.first()?.id)
        val emptyCampuses = gson.fromJson("[]", Array<CampusGeofenceDto>::class.java)?.toList()
        assertEquals(emptyList<CampusGeofenceDto>(), emptyCampuses)
    }
}
