package com.monitorung.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.monitorung.app.R
import com.monitorung.app.domain.model.ClassSession
import com.monitorung.app.domain.model.MonitoringState
import com.monitorung.app.domain.model.Schedule
import com.monitorung.app.presentation.MainActivity
import com.monitorung.app.util.parseScheduleTime
import java.time.format.DateTimeFormatter

const val EXTRA_NOTIFICATION_TAB = "extra_notification_tab"

internal enum class NotificationTone {
    BRAND,
    SUCCESS,
    WARNING,
}

internal enum class NotificationIconKind {
    BRAND,
    SCHEDULE,
    SYNC,
    LOCATION,
}

internal data class NotificationSpec(
    val channelId: String,
    val title: String,
    val summary: String,
    val bigText: String? = null,
    val inboxLines: List<String> = emptyList(),
    val inboxSummary: String? = null,
    val subText: String? = null,
    val tone: NotificationTone = NotificationTone.BRAND,
    val iconKind: NotificationIconKind = NotificationIconKind.BRAND,
    val priority: Int = NotificationCompat.PRIORITY_DEFAULT,
    val category: String = NotificationCompat.CATEGORY_REMINDER,
    val ongoing: Boolean = false,
    val onlyAlertOnce: Boolean = false,
    val chronometerStartMs: Long? = null,
    val destinationTab: String? = null,
)

private val DISPLAY_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

internal fun formatNotificationTime(raw: String): String =
    parseScheduleTime(raw)?.format(DISPLAY_TIME_FORMATTER) ?: raw.trim()

internal fun formatTimeRange(startTime: String, endTime: String): String =
    "${formatNotificationTime(startTime)}–${formatNotificationTime(endTime)} WITA"

internal fun formatRoomLabel(room: String?): String? =
    room?.trim()?.takeIf { it.isNotEmpty() }?.let { "Ruang $it" }

internal fun morningBriefSpec(schedules: List<Schedule>): NotificationSpec {
    if (schedules.isEmpty()) {
        val summary = "Tidak ada jadwal kuliah hari ini. Tetap jaga fokus belajarmu."
        return NotificationSpec(
            channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER,
            title = "Selamat pagi! Hari ini bebas kuliah",
            summary = summary,
            bigText = summary,
            subText = "Ringkasan Pagi",
            tone = NotificationTone.BRAND,
            iconKind = NotificationIconKind.SCHEDULE,
            priority = NotificationCompat.PRIORITY_DEFAULT,
            destinationTab = "schedule",
        )
    }

    val sorted = schedules.sortedBy { formatNotificationTime(it.startTime) }
    val first = sorted.first()
    val firstCourse = first.courseName.ifBlank { "Jadwal kuliah" }
    val summary = listOfNotNull(
        formatNotificationTime(first.startTime),
        firstCourse,
        formatRoomLabel(first.room),
    ).joinToString(" · ")

    val lines = sorted.take(5).map { schedule ->
        val course = schedule.courseName.ifBlank { "Jadwal kuliah" }
        val roomSuffix = schedule.room?.trim()?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""
        "${formatNotificationTime(schedule.startTime)}–${formatNotificationTime(schedule.endTime)} · $course$roomSuffix"
    }
    val inboxLines = if (sorted.size > 5) lines + "+${sorted.size - 5} kelas lainnya" else lines

    return NotificationSpec(
        channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER,
        title = "Selamat pagi! ${sorted.size} kelas hari ini",
        summary = summary,
        inboxLines = inboxLines,
        inboxSummary = "${sorted.size} jadwal · WITA",
        subText = "Ringkasan Pagi",
        tone = NotificationTone.BRAND,
        iconKind = NotificationIconKind.SCHEDULE,
        priority = NotificationCompat.PRIORITY_DEFAULT,
        destinationTab = "schedule",
    )
}

internal fun classReminderSpec(session: ClassSession): NotificationSpec {
    val timeRange = formatTimeRange(session.startTime, session.endTime)
    val roomLabel = formatRoomLabel(session.room)
    val summary = listOfNotNull(timeRange, roomLabel).joinToString(" · ")
    val bigText = buildString {
        append("Kelas ${session.courseName} dimulai pukul ${formatNotificationTime(session.startTime)} WITA")
        if (roomLabel != null) append(" di $roomLabel.") else append(".")
        append("\nPastikan izin lokasi dan penggunaan aktif sebelum kelas dimulai.")
    }
    return NotificationSpec(
        channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER,
        title = "2 jam lagi: ${session.courseName}",
        summary = summary,
        bigText = bigText,
        subText = "Pengingat Jadwal",
        tone = NotificationTone.BRAND,
        iconKind = NotificationIconKind.SCHEDULE,
        priority = NotificationCompat.PRIORITY_HIGH,
        category = NotificationCompat.CATEGORY_REMINDER,
        destinationTab = "schedule",
    )
}

internal fun monitoringSpec(session: ClassSession, state: MonitoringState): NotificationSpec {
    val timeRange = formatTimeRange(session.startTime, session.endTime)
    val meta = listOfNotNull(formatRoomLabel(session.room), timeRange).joinToString(" · ")
    val isOutside = state == MonitoringState.OUTSIDE_CLASS
    return NotificationSpec(
        channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_MONITORING,
        title = session.courseName,
        summary = if (isOutside) {
            "Terdeteksi di luar area kampus · $timeRange"
        } else {
            listOfNotNull("Monitoring aktif", meta.takeIf { it.isNotBlank() }).joinToString(" · ")
        },
        bigText = if (isOutside) {
            "Monitoring tetap berjalan, namun posisimu terdeteksi di luar area kampus.\n$meta"
        } else {
            "Pemantauan fokus belajar aktif selama kelas berlangsung.\n$meta"
        },
        subText = if (isOutside) "Di luar kampus" else "Di kampus",
        tone = if (isOutside) NotificationTone.WARNING else NotificationTone.BRAND,
        iconKind = NotificationIconKind.BRAND,
        priority = NotificationCompat.PRIORITY_LOW,
        category = NotificationCompat.CATEGORY_SERVICE,
        ongoing = true,
        onlyAlertOnce = true,
        chronometerStartMs = session.startTimestamp.takeIf { it > 0L },
        destinationTab = "home",
    )
}

internal fun syncReminderSpec(pendingCount: Int, minutesUntil22: Int): NotificationSpec {
    if (pendingCount <= 0) {
        val summary = "Tidak ada data tertunda menjelang batas 22:00 WITA."
        return NotificationSpec(
            channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_SYNC,
            title = "Semua data hari ini tersinkron",
            summary = summary,
            bigText = summary,
            subText = "Sinkronisasi",
            tone = NotificationTone.SUCCESS,
            iconKind = NotificationIconKind.SYNC,
            priority = NotificationCompat.PRIORITY_DEFAULT,
            category = NotificationCompat.CATEGORY_REMINDER,
            destinationTab = "home",
        )
    }

    return NotificationSpec(
        channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_SYNC,
        title = if (minutesUntil22 <= 15) "$pendingCount data belum terkirim" else "Pengingat sinkronisasi data",
        summary = "Kirim $pendingCount data sebelum batas 22:00 WITA.",
        bigText = "Ada $pendingCount catatan aktivitas menunggu dikirim ke server.\nKetuk untuk menyinkronkan sekarang sebelum sinkronisasi otomatis pukul 22:00 WITA.",
        subText = "Batas 22:00 WITA",
        tone = NotificationTone.WARNING,
        iconKind = NotificationIconKind.SYNC,
        priority = NotificationCompat.PRIORITY_HIGH,
        category = NotificationCompat.CATEGORY_REMINDER,
        destinationTab = "home",
    )
}

internal fun locationAlertSpec(session: ClassSession, isOnCampus: Boolean): NotificationSpec {
    val timeRange = formatTimeRange(session.startTime, session.endTime)
    return if (!isOnCampus) {
        NotificationSpec(
            channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER,
            title = "Terdeteksi di luar area kampus",
            summary = "Saat jam kuliah ${session.courseName} ($timeRange).",
            bigText = "Posisimu terdeteksi di luar area kampus saat mata kuliah ${session.courseName} berlangsung ($timeRange).\nJika kamu berada di dalam kelas, periksa izin dan sinyal lokasi perangkat.",
            subText = session.courseName,
            tone = NotificationTone.WARNING,
            iconKind = NotificationIconKind.LOCATION,
            priority = NotificationCompat.PRIORITY_HIGH,
            category = NotificationCompat.CATEGORY_STATUS,
            destinationTab = "home",
        )
    } else {
        NotificationSpec(
            channelId = SmartMonitoringManager.NOTIFICATION_CHANNEL_REMINDER,
            title = "Kembali di area kampus",
            summary = "Kehadiran tercatat untuk ${session.courseName}.",
            bigText = "Posisimu kembali terdeteksi di dalam area kampus selama kelas ${session.courseName} berlangsung.",
            subText = session.courseName,
            tone = NotificationTone.SUCCESS,
            iconKind = NotificationIconKind.LOCATION,
            priority = NotificationCompat.PRIORITY_HIGH,
            category = NotificationCompat.CATEGORY_STATUS,
            destinationTab = "home",
        )
    }
}

/**
 * Single source of truth for notification channels across Application and Manager startup.
 */
internal fun ensureNotificationChannels(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val existingIds = manager.notificationChannels.map { it.id }.toSet()
    val brandBlue = ContextCompat.getColor(context, R.color.notif_brand_blue)

    listOf(
        NotificationChannel(
            context.getString(R.string.channel_monitoring_id),
            context.getString(R.string.channel_monitoring_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_monitoring_desc)
            setShowBadge(false)
        },
        NotificationChannel(
            context.getString(R.string.channel_reminder_id),
            context.getString(R.string.channel_reminder_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_reminder_desc)
            enableLights(true)
            lightColor = brandBlue
        },
        NotificationChannel(
            context.getString(R.string.channel_sync_id),
            context.getString(R.string.channel_sync_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_sync_desc)
        },
    ).forEach { channel ->
        if (channel.id !in existingIds) {
            manager.createNotificationChannel(channel)
        }
    }
}

internal fun buildNotification(
    context: Context,
    id: Int,
    spec: NotificationSpec,
    action: NotificationCompat.Action? = null,
): Notification {
    val smallIcon = when (spec.iconKind) {
        NotificationIconKind.BRAND -> R.drawable.ic_notif_monitorung
        NotificationIconKind.SCHEDULE -> R.drawable.ic_notif_schedule
        NotificationIconKind.SYNC -> R.drawable.ic_notif_sync
        NotificationIconKind.LOCATION -> R.drawable.ic_notif_location
    }
    val accentColor = when (spec.tone) {
        NotificationTone.BRAND -> ContextCompat.getColor(context, R.color.notif_brand_blue)
        NotificationTone.SUCCESS -> ContextCompat.getColor(context, R.color.notif_success_teal)
        NotificationTone.WARNING -> ContextCompat.getColor(context, R.color.notif_warning_amber)
    }

    val tapIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        spec.destinationTab?.let { putExtra(EXTRA_NOTIFICATION_TAB, it) }
    }
    val pendingIntent = PendingIntent.getActivity(
        context,
        id,
        tapIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    val builder = NotificationCompat.Builder(context, spec.channelId)
        .setSmallIcon(smallIcon)
        .setColor(accentColor)
        .setContentTitle(spec.title)
        .setContentText(spec.summary)
        .setContentIntent(pendingIntent)
        .setPriority(spec.priority)
        .setCategory(spec.category)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setOngoing(spec.ongoing)
        .setAutoCancel(!spec.ongoing)
        .setOnlyAlertOnce(spec.onlyAlertOnce)

    spec.subText?.let { builder.setSubText(it) }

    if (spec.ongoing) {
        builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
    }
    spec.chronometerStartMs?.let { startMs ->
        builder.setWhen(startMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
    }

    if (spec.inboxLines.isNotEmpty()) {
        val inbox = NotificationCompat.InboxStyle().setBigContentTitle(spec.title)
        spec.inboxLines.forEach { inbox.addLine(it) }
        spec.inboxSummary?.let { inbox.setSummaryText(it) }
        builder.setStyle(inbox)
    } else {
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(spec.bigText ?: spec.summary))
    }

    if (action != null) {
        builder.addAction(action)
    }

    return builder.build()
}
