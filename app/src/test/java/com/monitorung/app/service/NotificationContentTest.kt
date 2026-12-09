package com.monitorung.app.service

import androidx.core.app.NotificationCompat
import com.monitorung.app.domain.model.ClassSession
import com.monitorung.app.domain.model.MonitoringState
import com.monitorung.app.domain.model.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationContentTest {

    private fun schedule(
        id: String,
        start: String,
        end: String,
        subject: String,
        room: String? = null,
    ) = Schedule(
        id = id,
        studentId = "stu-1",
        dayOfWeek = 1,
        startTime = start,
        endTime = end,
        campusId = null,
        room = room,
        subjectNameRaw = subject,
        lecturerNameRaw = null,
        subjectId = null,
        lecturerId = null,
        isActive = true,
        subjectName = subject,
        lecturerName = null,
    )

    private fun session(
        courseName: String = "Algoritma & Struktur Data",
        room: String = "Lab Komputer 2",
        start: String = "8:00",
        end: String = "10:00:00",
        startTimestamp: Long = 1_700_000_000_000L,
    ) = ClassSession(
        scheduleId = "sched-1",
        courseName = courseName,
        room = room,
        dayOfWeek = 1,
        startTime = start,
        endTime = end,
        startTimestamp = startTimestamp,
        endTimestamp = startTimestamp + 7_200_000L,
    )

    @Test
    fun `formatNotificationTime normalizes schedule time formats`() {
        assertEquals("08:00", formatNotificationTime("08:00:00"))
        assertEquals("08:00", formatNotificationTime("8:00"))
        assertEquals("08:30", formatNotificationTime("08.30"))
        assertEquals("tidak-valid", formatNotificationTime(" tidak-valid "))
    }

    @Test
    fun `morningBriefSpec handles empty schedule list cleanly`() {
        val spec = morningBriefSpec(emptyList())
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER, spec.channelId)
        assertEquals("Selamat pagi! Hari ini bebas kuliah", spec.title)
        assertEquals("schedule", spec.destinationTab)
        assertTrue(spec.inboxLines.isEmpty())
    }

    @Test
    fun `morningBriefSpec sorts schedules caps at five lines and omits blank room`() {
        val schedules = listOf(
            schedule("6", "15:00", "16:40", "Basis Data", "R-301"),
            schedule("1", "8:00", "09:40:00", "Kalkulus I", "   "),
            schedule("4", "13.00", "14:40", "Jaringan Komputer", null),
            schedule("2", "10:00", "11:40", "Pemrograman Web", "Lab 1"),
            schedule("5", "14:00", "15:00", "Statistika", "R-204"),
            schedule("3", "11:45", "12:45", "Etika Profesi", "Aula"),
        )

        val spec = morningBriefSpec(schedules)
        assertEquals("Selamat pagi! 6 kelas hari ini", spec.title)
        assertEquals("08:00 · Kalkulus I", spec.summary)
        assertFalse(spec.summary.contains("Ruang"))
        assertEquals(6, spec.inboxLines.size)
        assertEquals("08:00–09:40 · Kalkulus I", spec.inboxLines[0])
        assertEquals("10:00–11:40 · Pemrograman Web (Lab 1)", spec.inboxLines[1])
        assertEquals("+1 kelas lainnya", spec.inboxLines[5])
        assertEquals("6 jadwal · WITA", spec.inboxSummary)
    }

    @Test
    fun `classReminderSpec omits blank room and formats WITA range`() {
        val spec = classReminderSpec(session(room = "  ", start = "8:00", end = "10:00:00"))
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER, spec.channelId)
        assertEquals("2 jam lagi: Algoritma & Struktur Data", spec.title)
        assertEquals("08:00–10:00 WITA", spec.summary)
        assertFalse(spec.bigText!!.contains("Ruang"))
        assertTrue(spec.bigText!!.contains("pukul 08:00 WITA."))
        assertEquals("schedule", spec.destinationTab)
    }

    @Test
    fun `monitoringSpec adapts tone subText and chronometer by monitoring state`() {
        val inClass = monitoringSpec(session(), MonitoringState.IN_CLASS)
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_MONITORING, inClass.channelId)
        assertEquals(NotificationTone.BRAND, inClass.tone)
        assertEquals("Di kampus", inClass.subText)
        assertTrue(inClass.ongoing)
        assertTrue(inClass.onlyAlertOnce)
        assertEquals(1_700_000_000_000L, inClass.chronometerStartMs)
        assertEquals("home", inClass.destinationTab)

        val outside = monitoringSpec(session(), MonitoringState.OUTSIDE_CLASS)
        assertEquals(NotificationTone.WARNING, outside.tone)
        assertEquals("Di luar kampus", outside.subText)
        assertTrue(outside.summary.contains("08:00–10:00 WITA"))
    }

    @Test
    fun `syncReminderSpec routes to sync channel and separates synced vs pending states`() {
        val calm = syncReminderSpec(pendingCount = 0, minutesUntil22 = 15)
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_SYNC, calm.channelId)
        assertEquals(NotificationTone.SUCCESS, calm.tone)
        assertEquals(NotificationCompat.PRIORITY_DEFAULT, calm.priority)
        assertEquals("Semua data hari ini tersinkron", calm.title)

        val urgent = syncReminderSpec(pendingCount = 4, minutesUntil22 = 15)
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_SYNC, urgent.channelId)
        assertEquals(NotificationTone.WARNING, urgent.tone)
        assertEquals(NotificationCompat.PRIORITY_HIGH, urgent.priority)
        assertEquals("4 data belum terkirim", urgent.title)
        assertTrue(urgent.summary.contains("4 data"))
    }

    @Test
    fun `locationAlertSpec distinguishes outside campus warning from return success`() {
        val outside = locationAlertSpec(session(), isOnCampus = false)
        assertEquals(SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER, outside.channelId)
        assertEquals(NotificationTone.WARNING, outside.tone)
        assertEquals("Terdeteksi di luar area kampus", outside.title)
        assertEquals(NotificationIconKind.LOCATION, outside.iconKind)

        val returned = locationAlertSpec(session(), isOnCampus = true)
        assertEquals(NotificationTone.SUCCESS, returned.tone)
        assertEquals("Kembali di area kampus", returned.title)
        assertEquals("home", returned.destinationTab)
    }
}
