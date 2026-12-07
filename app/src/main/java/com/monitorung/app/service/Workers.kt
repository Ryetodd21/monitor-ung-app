package com.monitorung.app.service

import androidx.core.content.edit
import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.monitorung.app.data.local.dao.AppUsageLogDao
import com.monitorung.app.data.local.dao.LocationLogDao
import com.monitorung.app.domain.model.ClassSession
import com.monitorung.app.domain.repository.AuthRepository
import com.monitorung.app.domain.repository.ScheduleRepository
import com.monitorung.app.util.AppConstants
import com.monitorung.app.util.SecurePrefs
import com.monitorung.app.util.SessionPrefsKeys
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class MorningNotificationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val monitoringManager: SmartMonitoringManager,
    private val notificationScheduler: NotificationScheduler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        monitoringManager.showMorningNotification()
        notificationScheduler.scheduleMorningNotification(afterTrigger = true)
        return Result.success()
    }
}

@HiltWorker
class ClassReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val monitoringManager: SmartMonitoringManager,
    private val notificationScheduler: NotificationScheduler,
    private val scheduleRepository: ScheduleRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val scheduleId = inputData.getString("schedule_id") ?: return Result.failure()
        // Jadwal dihapus/dinonaktifkan sejak worker dipasang: berhenti, jangan re-arm.
        if (scheduleRepository.getActiveScheduleById(scheduleId) == null) return Result.success()
        val session = ClassSession(
            scheduleId = scheduleId,
            courseName = inputData.getString("course_name") ?: "",
            room = inputData.getString("room") ?: "",
            dayOfWeek = inputData.getInt("day_of_week", 1),
            startTime = inputData.getString("start_time") ?: "",
            endTime = inputData.getString("end_time") ?: "",
            startTimestamp = inputData.getLong("start_timestamp", System.currentTimeMillis()),
            endTimestamp = inputData.getLong("end_timestamp", System.currentTimeMillis()),
            campusId = inputData.getString("campus_id"),
        )
        monitoringManager.showClassReminderNotification(session)
        // One-shot work never repeats. Re-arm for next week before returning —
        // minDaysAhead=7 because "next occurrence" right now resolves to today.
        notificationScheduler.scheduleClassReminder(session, minDaysAhead = 7)
        return Result.success()
    }
}

@HiltWorker
class ClassStartWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val monitoringManager: SmartMonitoringManager,
    private val notificationScheduler: NotificationScheduler,
    private val scheduleRepository: ScheduleRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val scheduleId = inputData.getString("schedule_id") ?: return Result.failure()
        if (scheduleRepository.getActiveScheduleById(scheduleId) == null) return Result.success()
        val session = ClassSession(
            scheduleId = scheduleId,
            courseName = inputData.getString("course_name") ?: "",
            room = inputData.getString("room") ?: "",
            dayOfWeek = inputData.getInt("day_of_week", 1),
            startTime = inputData.getString("start_time") ?: "",
            endTime = inputData.getString("end_time") ?: "",
            startTimestamp = inputData.getLong("start_timestamp", System.currentTimeMillis()),
            endTimestamp = inputData.getLong("end_timestamp", System.currentTimeMillis()),
            campusId = inputData.getString("campus_id"),
        )
        monitoringManager.startClassMonitoring(session)
        // Jangkar foreground agar proses tidak dimatikan selama kelas. Bisa ditolak
        // OS (FGS dari latar belakang); monitoring in-process di atas tetap jalan.
        SmartMonitoringService.tryStart(applicationContext)
        // Re-arm for next week — see ClassReminderWorker.
        notificationScheduler.scheduleClassStart(session, minDaysAhead = 7)
        return Result.success()
    }
}

@HiltWorker
class ClassEndWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val monitoringManager: SmartMonitoringManager,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val session = ClassSession(
            scheduleId = inputData.getString("schedule_id") ?: return Result.failure(),
            courseName = inputData.getString("course_name") ?: "",
            room = inputData.getString("room") ?: "",
            dayOfWeek = inputData.getInt("day_of_week", 1),
            startTime = inputData.getString("start_time") ?: "",
            endTime = inputData.getString("end_time") ?: "",
            startTimestamp = inputData.getLong("start_timestamp", 0),
            endTimestamp = inputData.getLong("end_timestamp", 0),
            campusId = inputData.getString("campus_id"),
        )
        return if (monitoringManager.completeClass(session)) Result.success()
        else if (runAttemptCount >= AppConstants.MAX_WORKER_RETRY_ATTEMPTS) Result.failure()
        else Result.retry()
    }
}

@HiltWorker
class SyncReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val monitoringManager: SmartMonitoringManager,
    private val notificationScheduler: NotificationScheduler,
    private val authRepository: AuthRepository,
    private val appUsageLogDao: AppUsageLogDao,
    private val locationLogDao: LocationLogDao,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val pendingCount = authRepository.awaitStudentId()?.let { studentId ->
            appUsageLogDao.getPendingCount(studentId) + locationLogDao.getPendingCount(studentId)
        } ?: 0
        monitoringManager.showSyncReminderNotification(pendingCount, minutesUntil22 = 15)
        notificationScheduler.scheduleSyncReminder(pendingCount, afterTrigger = true)
        return Result.success()
    }
}

@HiltWorker
class AutoSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val dataSyncManager: DataSyncManager,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // EncryptedSharedPreferences — same scheme as auth/session prefs.
        // The `auto_sync_enabled` flag isn't sensitive on its own but this
        // brings `monitor_prefs` in line with the rest of the storage stack.
        val prefs = SecurePrefs.get(applicationContext, "monitor_prefs")
        val autoSync = prefs.getBoolean("auto_sync_enabled", true)
        dataSyncManager.scheduleAutoSync(afterTrigger = true)
        if (!autoSync) return Result.success()
        return if (dataSyncManager.syncPendingData()) Result.success()
        else if (runAttemptCount >= AppConstants.MAX_WORKER_RETRY_ATTEMPTS) Result.failure()
        else Result.retry()
    }
}

@HiltWorker
class DataSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val dataSyncManager: DataSyncManager,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val result = dataSyncManager.syncPendingData()
        // FIX H2: cap retries at 3 to prevent infinite loop on persistent failure.
        // Without this, a server outage or malformed response causes WorkManager
        // to retry forever (~5h exponential backoff cap), draining battery.
        return if (result) Result.success() else {
            if (runAttemptCount >= AppConstants.MAX_WORKER_RETRY_ATTEMPTS) Result.failure() else Result.retry()
        }
    }
}

@HiltWorker
class MonitoringKeepAliveWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Read the session prefs directly — SmartMonitoringService.onStartCommand
        // does the same check and will restore the monitoring cycle from there.
        // Starting the service wakes it up if the OS killed it (e.g. after 1 day
        // of the app not being opened). onTaskRemoved() already handles the
        // swiped-away case; this worker handles the system-killed case.
        val sessionPrefs = SecurePrefs.get(applicationContext, SessionPrefsKeys.PREFS_NAME)
        val scheduleId = sessionPrefs.getString(SessionPrefsKeys.KEY_SID, null)
        val endTs = sessionPrefs.getLong(SessionPrefsKeys.KEY_END_TS, 0L)

        if (scheduleId.isNullOrEmpty()) {
            // No active session — nothing to restore
            return Result.success()
        }
        if (endTs > 0 && System.currentTimeMillis() >= endTs) {
            // Session has already ended — clear prefs so we don't keep waking the service
            sessionPrefs.edit {
                clear()
            }
            return Result.success()
        }

        // Session is active — start/restart the service so it restores monitoring.
        // START_STICKY tells the OS to recreate the service if it was killed.
        SmartMonitoringService.tryStart(applicationContext)
        return Result.success()
    }
}

/** Legacy no-op worker kept only so existing periodic work entries complete cleanly. */
@HiltWorker
class BackgroundSotWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = Result.success()
}
