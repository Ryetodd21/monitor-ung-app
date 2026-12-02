package com.monitorung.app.service

import androidx.core.content.edit
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.*
import com.monitorung.app.data.local.dao.AppUsageLogDao
import com.monitorung.app.data.local.dao.LocationLogDao
import com.monitorung.app.data.remote.api.MonitorUNGApi
import com.monitorung.app.data.remote.dto.BatchLogRequest
import com.monitorung.app.data.remote.dto.parseApiErrorDetail
import com.monitorung.app.data.remote.dto.toDto
import com.monitorung.app.data.remote.dto.toSyncDto
import com.monitorung.app.domain.repository.AuthRepository
import com.monitorung.app.util.getBatteryLevel
import com.monitorung.app.util.isDeviceCharging
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal sealed interface BatchSyncOutcome {
    data class Synced(val count: Int, val remaining: Boolean) : BatchSyncOutcome
    data object Unauthorized : BatchSyncOutcome
    data class Failed(val message: String) : BatchSyncOutcome
}

/**
 * Jalur tunggal kirim batch log pending ke `/api/logs/batch` (dipakai sinkronisasi manual & otomatis).
 * Mengulang sekali saat `409 Conflict` (balapan transaksi/MQTT) dan hanya menandai baris yang di-ACK server.
 */
internal suspend fun syncPendingBatches(
    context: Context,
    api: MonitorUNGApi,
    authRepository: AuthRepository,
    appUsageLogDao: AppUsageLogDao,
    locationLogDao: LocationLogDao,
    maxBatches: Int = 10,
): BatchSyncOutcome {
    val studentId = authRepository.awaitStudentId() ?: return BatchSyncOutcome.Failed("No user")
    val deviceId = com.monitorung.app.util.installationId(context)
    var totalSynced = 0

    repeat(maxBatches) {
        val token = authRepository.getAccessToken() ?: return BatchSyncOutcome.Unauthorized
        val pendingUsage = appUsageLogDao.getPending(studentId, 100)
        val pendingLocationRaw = locationLogDao.getPending(studentId, 100)
        if (pendingUsage.isEmpty() && pendingLocationRaw.isEmpty()) {
            return BatchSyncOutcome.Synced(totalSynced, remaining = false)
        }
        // Baris lokasi pra-upgrade tanpa koordinat (GPS gagal indoor) tidak dikirim sebagai (0.0, 0.0).
        val (pendingLocation, invalidLocations) = pendingLocationRaw.partition { it.latitude != null && it.longitude != null }
        if (invalidLocations.isNotEmpty()) {
            locationLogDao.markSynced(invalidLocations.map { it.id })
        }
        if (pendingUsage.isEmpty() && pendingLocation.isEmpty()) return@repeat

        val usageDtos = pendingUsage.map { it.toSyncDto() }
        val locationDtos = pendingLocation.map { it.toDto() }
        var response = api.postBatchLogs(
            "Bearer $token",
            BatchLogRequest(deviceId, UUID.randomUUID().toString(), usageDtos, locationDtos),
        )
        if (response.code() == 409) {
            val retryToken = authRepository.getAccessToken() ?: token
            response = api.postBatchLogs(
                "Bearer $retryToken",
                BatchLogRequest(deviceId, UUID.randomUUID().toString(), usageDtos, locationDtos),
            )
        }
        when {
            response.isSuccessful -> {
                val body = response.body() ?: return BatchSyncOutcome.Failed("Respons sync kosong")
                val syncedIds = body.syncedClientIds.toSet()
                appUsageLogDao.markSynced(pendingUsage.filter { "usage:${it.id}" in syncedIds })
                locationLogDao.markSynced(pendingLocation.filter { "location:${it.id}" in syncedIds }.map { it.id })
                context.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE).edit {
                    putLong("last_sync_${studentId}", System.currentTimeMillis())
                }
                totalSynced += syncedIds.size
                if (syncedIds.isEmpty()) return BatchSyncOutcome.Failed("Server tidak mengakui item batch")
            }
            response.code() == 401 -> return BatchSyncOutcome.Unauthorized
            else -> return BatchSyncOutcome.Failed(
                parseApiErrorDetail(response) ?: "Sinkronisasi gagal (${response.code()})"
            )
        }
    }
    val remaining = appUsageLogDao.getPendingCount(studentId) > 0 || locationLogDao.getPendingCount(studentId) > 0
    return BatchSyncOutcome.Synced(totalSynced, remaining = remaining)
}

@Singleton
class DataSyncManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val api: MonitorUNGApi,
    private val authRepository: AuthRepository,
    private val appUsageLogDao: AppUsageLogDao,
    private val locationLogDao: LocationLogDao,
    private val notificationScheduler: NotificationScheduler,
) {
    private val workManager = WorkManager.getInstance(context)

    companion object {
        private const val SYNC_WORK_NAME = "data_sync_pending"
        // Battery thresholds — sync only proceeds if battery >= this level
        private const val BATTERY_THRESHOLD_LOW = 20
        // Sync only proceeds if battery is above threshold, unless charging
        private const val BATTERY_THRESHOLD_NORMAL = 15
    }

    /**
     * Sync all pending data. If not within 22:00-04:00 WITA window,
     * data stays queued. If no internet, queues a network-constrained work.
     * If battery is critically low (< 15%) and device is not charging, defers sync.
     */
    suspend fun syncPendingData(): Boolean {
        val now = LocalTime.now(ZoneId.of("Asia/Makassar"))
        if (now.isBefore(LocalTime.of(22, 0)) && !now.isBefore(LocalTime.of(4, 0))) {
            scheduleAutoSync()
            return true // Deferred to nightly work, not a failed network attempt.
        }

        if (!hasInternet()) {
            scheduleNetworkConstrainedSync()
            return false
        }

        // Battery-aware check: skip sync if battery is critically low and not charging
        val batteryLevel = getBatteryLevel(context)
        val isCharging = isDeviceCharging(context)
        if (batteryLevel < BATTERY_THRESHOLD_LOW && !isCharging) {
            // Defer sync — device is low on battery and not charging
            scheduleBatteryDeferredSync()
            return false
        }

        return try {
            when (val outcome = syncPendingBatches(context, api, authRepository, appUsageLogDao, locationLogDao)) {
                is BatchSyncOutcome.Synced -> {
                    runCatching {
                        locationLogDao.deleteOldSynced(System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000)
                    }
                    !outcome.remaining
                }
                BatchSyncOutcome.Unauthorized -> {
                    // A transient refresh failure also returns the original 401; keep nightly work.
                    if (authRepository.getRefreshToken() == null) cancelAutoSync()
                    false
                }
                is BatchSyncOutcome.Failed -> false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            scheduleNetworkConstrainedSync()
            false
        }
    }

    /**
     * Network-only sync — no battery constraint since WorkManager will
     * respect system battery-saver mode automatically.
     */
    fun scheduleNetworkConstrainedSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val work = OneTimeWorkRequestBuilder<DataSyncWorker>()
            .setConstraints(constraints)
            .addTag("data_sync")
            .build()

        workManager.enqueueUniqueWork(
            SYNC_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            work
        )
    }

    /**
     * Battery-deferred sync: only runs when battery is NOT low.
     * WorkManager automatically skips this when system battery-saver is active.
     */
    private fun scheduleBatteryDeferredSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        val work = OneTimeWorkRequestBuilder<DataSyncWorker>()
            .setConstraints(constraints)
            .addTag("data_sync_battery_aware")
            .build()

        workManager.enqueueUniqueWork(
            "data_sync_battery_deferred",
            ExistingWorkPolicy.KEEP,
            work
        )
    }

    fun scheduleSyncReminder(pendingCount: Int) {
        notificationScheduler.scheduleSyncReminder(pendingCount)
    }

    fun scheduleAutoSync(forTomorrow: Boolean = false) = notificationScheduler.scheduleAutoSync(forTomorrow)

    fun cancelAutoSync() {
        workManager.cancelUniqueWork(SYNC_WORK_NAME)
        workManager.cancelUniqueWork("data_sync_battery_deferred")
        workManager.cancelUniqueWork(NotificationScheduler.WORK_SYNC_SEND)
        workManager.cancelAllWorkByTag(NotificationScheduler.WORK_SYNC_SEND)
    }

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

}
