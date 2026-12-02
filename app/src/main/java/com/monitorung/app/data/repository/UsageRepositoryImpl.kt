package com.monitorung.app.data.repository

import androidx.core.content.edit
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.monitorung.app.data.local.dao.AppUsageLogDao
import com.monitorung.app.data.local.dao.LocationLogDao
import com.monitorung.app.data.local.entity.AppUsageLogEntity
import com.monitorung.app.data.local.entity.LocationLogEntity
import com.monitorung.app.data.lock.UnlockTracker
import com.monitorung.app.data.remote.api.MonitorUNGApi
import com.monitorung.app.data.snapshot.classUsage
import com.monitorung.app.service.BatchSyncOutcome
import com.monitorung.app.service.syncPendingBatches
import com.monitorung.app.domain.model.AppUsageLog
import com.monitorung.app.domain.model.DailyUsageBreakdown
import com.monitorung.app.domain.model.Schedule
import com.monitorung.app.domain.model.SyncState
import com.monitorung.app.domain.model.SyncStatus
import com.monitorung.app.domain.model.TodayAggregate
import com.monitorung.app.domain.model.ThirtyDayAggregate
import com.monitorung.app.domain.repository.AuthRepository
import com.monitorung.app.domain.repository.CampusConfigRepository
import com.monitorung.app.domain.repository.ScheduleRepository
import com.monitorung.app.domain.repository.UsageRepository
import com.monitorung.app.util.AppCategorizer
import com.monitorung.app.util.parseScheduleTime
import com.monitorung.app.util.witaDateFlow
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.flowOn
import java.time.ZoneId
import java.util.*
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UsageRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appUsageLogDao: AppUsageLogDao,
    private val locationLogDao: LocationLogDao,
    private val api: MonitorUNGApi,
    private val authRepository: AuthRepository,
    private val scheduleRepository: ScheduleRepository,
    private val campusConfigRepository: CampusConfigRepository,
    private val unlockTracker: UnlockTracker,
) : UsageRepository {

    private val usageStatsManager: UsageStatsManager by lazy {
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    }

    override suspend fun collectAppUsage(): Result<AppUsageLog> {
        return try {
            if (!com.monitorung.app.util.hasUsageStatsPermission(context)) {
                return Result.failure(Exception("PACKAGE_USAGE_STATS permission not granted"))
            }

            val now = System.currentTimeMillis()
            val currentClass = scheduleRepository.getCurrentClass()
            val zone = java.time.ZoneId.of("Asia/Makassar")
            val date = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()

            // Tanpa kelas aktif, tetap koleksi pemakaian sepanjang hari. Sebelumnya
            // fungsi ini langsung gagal dengan "No active class schedule", sehingga
            // Beranda tidak pernah menampilkan data apa pun saat mahasiswa memakai HP
            // di luar jam kuliah.
            val usage: Map<String, Long>
            val windowStart: Long
            val windowEnd: Long
            if (currentClass != null) {
                val classStart = date.atTime(parseScheduleTime(currentClass.startTime)
                    ?: return Result.failure(Exception("Invalid class start"))).atZone(zone).toInstant().toEpochMilli()
                val classEnd = date.atTime(parseScheduleTime(currentClass.endTime)
                    ?: return Result.failure(Exception("Invalid class end"))).atZone(zone).toInstant().toEpochMilli()
                windowStart = classStart
                windowEnd = minOf(now, classEnd)
                usage = usageStatsManager.classUsage(windowStart, windowEnd, context.packageName)
            } else {
                windowStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
                windowEnd = now
                usage = usageStatsManager.classUsage(windowStart, windowEnd, context.packageName)
            }
            val total = (usage.values.sum() / 60_000).toInt()
            val social = (usage.filterKeys { AppCategorizer.categorize(it) == "social_media" }.values.sum() / 60_000).toInt()
            val game = (usage.filterKeys { AppCategorizer.categorize(it) == "game" }.values.sum() / 60_000).toInt()
            val studentId = authRepository.awaitStudentId()
                ?: return Result.failure(Exception("No logged-in user"))
            val inClass = currentClass != null
            val entity = AppUsageLogEntity(
                studentId = studentId,
                logDate = date.toString(),
                logTimestamp = now,
                totalScreenTimeMinutes = total,
                socialMediaTimeMinutes = social,
                gameTimeMinutes = game,
                otherAppTimeMinutes = (total - social - game).coerceAtLeast(0),
                unlockCount = unlockTracker.getTodayCount(),
                usedDuringClass = inClass,
                scheduleId = currentClass?.id,
                // Baris tanpa jadwal hanya ringkasan gabungan untuk tampilan; server
                // hanya menerima pemakaian saat kelas.
                syncStatus = if (currentClass != null) "PENDING" else "LOCAL",
            )
            appUsageLogDao.replaceDay(entity)
            Result.success((appUsageLogDao.getByDate(studentId, date.toString(), currentClass?.id) ?: entity).toDomain())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getRecentUsage(limit: Int): Flow<List<AppUsageLog>> {
        return authRepository.getCurrentUser()
            .map { it?.studentId ?: "" }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                appUsageLogDao.getRecent(studentId, limit).map { entities ->
                    entities.map { it.toDomain() }
                }
            }
    }

    /**
     * Day-level aggregate that powers the HomeScreen's metric tiles. Without
     * this, the UI showed `getRecent(3).firstOrNull()` — the LATEST 45-min
     * interval — which read as "screen time tidak sesuai" / "social media tidak
     * terbaca" / "game tidak terbaca" because users expected day totals.
     *
     * Sums the four time-minute columns; takes MAX(unlock_count) (the
     * underlying counter is itself a daily running total, so SUM would
     * double-count); OR-collapses `used_during_class` so a single class-time
     * collection flips the day flag.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getTodayAggregate(): Flow<TodayAggregate> {
        return authRepository.getCurrentUser()
            .map { it?.studentId ?: "" }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                if (studentId.isEmpty()) {
                    kotlinx.coroutines.flow.flowOf(TodayAggregate.EMPTY)
                } else witaDateFlow().flatMapLatest { date ->
                    val today = date.toString()
                    appUsageLogDao.getDayTotals(studentId, today).map { proj ->
                        if (proj.totalScreenTimeMinutes == 0 &&
                            proj.socialMediaTimeMinutes == 0 &&
                            proj.gameTimeMinutes == 0
                        ) {
                            TodayAggregate.EMPTY
                        } else {
                            TodayAggregate(
                                studentId = studentId,
                                logDate = today,
                                logTimestamp = System.currentTimeMillis(),
                                totalScreenTimeMinutes = proj.totalScreenTimeMinutes,
                                socialMediaTimeMinutes = proj.socialMediaTimeMinutes,
                                gameTimeMinutes = proj.gameTimeMinutes,
                                unlockCount = proj.unlockCount,
                                usedDuringClass = proj.usedDuringClass == 1,
                            )
                        }
                    }
                }
            }
    }

    override suspend fun syncPendingLogs(): Result<Int> {
        return try {
            when (val outcome = syncPendingBatches(context, api, authRepository, appUsageLogDao, locationLogDao)) {
                is BatchSyncOutcome.Synced -> Result.success(outcome.count)
                BatchSyncOutcome.Unauthorized -> Result.failure(Exception("Sesi habis, silakan masuk ulang"))
                is BatchSyncOutcome.Failed -> Result.failure(Exception(outcome.message))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getDailyUsageBreakdown(): Flow<DailyUsageBreakdown> {
        return authRepository.getCurrentUser()
            .map { it?.studentId ?: "" }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                if (studentId.isEmpty()) {
                    kotlinx.coroutines.flow.flowOf(DailyUsageBreakdown.EMPTY)
                } else witaDateFlow().flatMapLatest { date ->
                    val zone = ZoneId.of("Asia/Makassar")
                    val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
                    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    combine(
                        appUsageLogDao.getDayTotals(studentId, date.toString()),
                        scheduleRepository.getSchedulesByDay(date.dayOfWeek.value),
                        locationLogDao.observeDayCount(studentId, dayStart, dayEnd),
                    ) { _, schedules, _ -> schedules }.mapLatest { schedules ->
                        calculateDailyUsageBreakdown(studentId, schedules)
                    }
                }
            }
            .flowOn(kotlinx.coroutines.Dispatchers.IO)
    }

    private suspend fun calculateDailyUsageBreakdown(
        studentId: String,
        schedules: List<Schedule>,
    ): DailyUsageBreakdown {
        val now = System.currentTimeMillis()
        val zone = TimeZone.getTimeZone("Asia/Makassar")
        val calendar = Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dayStart = calendar.timeInMillis
        val dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK).let { if (it == Calendar.SUNDAY) 7 else it - 1 }
        val scheduledClasses = schedules.filter { it.isActive && it.dayOfWeek == dayOfWeek }.mapNotNull { schedule ->
            val start = parseScheduleTime(schedule.startTime) ?: return@mapNotNull null
            val end = parseScheduleTime(schedule.endTime) ?: return@mapNotNull null
            val from = dayStart + start.hour * 3_600_000L + start.minute * 60_000L
            val to = dayStart + end.hour * 3_600_000L + end.minute * 60_000L
            if (to > from) schedule to (from until to) else null
        }
        val windows = scheduledClasses.map { it.second }
        val events = usageStatsManager.queryEvents(dayStart, now)
        val event = android.app.usage.UsageEvents.Event()
        val ownPackage = context.packageName
        val foreground = mutableMapOf<String, Long>()
        val intervals = mutableListOf<LongRange>()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val packageName = event.packageName
            when (event.eventType) {
                android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED ->
                    if (packageName != null && packageName != ownPackage) {
                        foreground[packageName] = event.timeStamp
                    }
                android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED ->
                    if (packageName != null) {
                        foreground.remove(packageName)?.let { start ->
                            if (event.timeStamp > start) intervals += start..event.timeStamp
                        }
                    }
                android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    foreground.values.forEach { start ->
                        if (event.timeStamp > start) intervals += start..event.timeStamp
                    }
                    foreground.clear()
                }
            }
        }
        foreground.values.forEach { start -> if (now > start) intervals += start..now }
        val (scheduledMinutes, outsideMinutes) = com.monitorung.app.domain.model.usageMinutesBySchedule(intervals, windows)
        val attended = scheduledClasses.count { (schedule, window) ->
            if (schedule.campusId != null) {
                locationLogDao.hasCampusPresence(studentId, schedule.campusId, window.first, minOf(window.last + 1, now))
            } else {
                locationLogDao.hasSchedulePresence(studentId, schedule.id, window.first, minOf(window.last + 1, now))
            }
        }
        return DailyUsageBreakdown(
            scheduledMinutes = scheduledMinutes,
            outsideScheduleMinutes = outsideMinutes,
            scheduledClassCount = windows.size,
            attendedClassCount = attended,
            absentClassCount = scheduledClasses.count { (_, window) -> window.last < now } -
                scheduledClasses.count { (schedule, window) ->
                    window.last < now && if (schedule.campusId != null) {
                        locationLogDao.hasCampusPresence(studentId, schedule.campusId, window.first, window.last + 1)
                    } else {
                        locationLogDao.hasSchedulePresence(studentId, schedule.id, window.first, window.last + 1)
                    }
                },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun get30DayAggregate(): Flow<ThirtyDayAggregate> {
        return authRepository.getCurrentUser()
            .map { it?.studentId ?: "" }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                if (studentId.isEmpty()) {
                    kotlinx.coroutines.flow.flowOf(ThirtyDayAggregate.EMPTY)
                } else witaDateFlow().flatMapLatest { date ->
                    appUsageLogDao.get30DayAggregate(studentId, date.minusDays(30).toString()).map { proj ->
                        ThirtyDayAggregate(
                            activeDays = proj.activeDays,
                            totalScreenTimeMinutes = proj.totalScreenTimeMinutes,
                            totalSocialMediaMinutes = proj.socialMediaTimeMinutes,
                            totalGameMinutes = proj.gameTimeMinutes,
                            maxUnlockCount = proj.maxUnlockCount,
                            daysUsedDuringClass = proj.usedDuringClass,
                        )
                    }
                }
            }
    }

    /**
     * Recent geofence checks for the HomeScreen "Lokasi terakhir" indicator.
     * Backed by Room's Flow-on-table-change — no polling, no manual refresh.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getRecentLocations(limit: Int): Flow<List<com.monitorung.app.domain.model.LocationLog>> {
        return authRepository.getCurrentUser()
            .map { it?.studentId ?: "" }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                if (studentId.isEmpty()) {
                    kotlinx.coroutines.flow.flowOf(emptyList())
                } else {
                    locationLogDao.getRecent(studentId, limit).map { entities ->
                        entities.map { it.toLocationDomain() }
                    }
                }
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getSyncState(): Flow<SyncState> {
        // Diamati dari Room: hitungan pending ikut turun setelah sinkron, bukan
        // hanya saat data user berubah.
        return authRepository.getCurrentUser()
            .map { it?.studentId }
            .distinctUntilChanged()
            .flatMapLatest { studentId ->
                if (studentId == null) return@flatMapLatest kotlinx.coroutines.flow.flowOf(SyncState(pendingCount = 0))
                kotlinx.coroutines.flow.combine(
                    appUsageLogDao.observePendingCount(studentId),
                    locationLogDao.observePendingCount(studentId),
                ) { appPending, locPending ->
                    val lastSync = context.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
                        .getLong("last_sync_${studentId}", 0L)
                        .takeIf { it > 0L }
                    SyncState(pendingCount = appPending + locPending, lastSyncTimestamp = lastSync)
                }
            }
            .distinctUntilChanged()
    }

    /**
     * Safely parse a `sync_status` column value into [SyncStatus].
     *
     * `SyncStatus.valueOf` throws [IllegalArgumentException] if the string
     * doesn't match an enum constant. If a row in the DB ever holds a
     * value outside the current enum set (e.g. a stale migration, a
     * future enum value seen from a downgraded APK, or manual DB
     * edits), we'd crash during entity → domain mapping and lose the
     * entire row. Fall back to PENDING so the row stays usable and
     * the next sync attempt can re-evaluate.
     */
    private fun safeSyncStatus(value: String?): SyncStatus =
        if (value == null) SyncStatus.PENDING
        else runCatching { SyncStatus.valueOf(value) }.getOrDefault(SyncStatus.PENDING)

    private fun AppUsageLogEntity.toDomain() = AppUsageLog(
        id = id,
        studentId = studentId,
        logDate = logDate,
        logTimestamp = logTimestamp,
        totalScreenTimeMinutes = totalScreenTimeMinutes,
        socialMediaTimeMinutes = socialMediaTimeMinutes,
        gameTimeMinutes = gameTimeMinutes,
        unlockCount = unlockCount,
        usedDuringClass = usedDuringClass,
        syncStatus = safeSyncStatus(syncStatus)
    )

    private fun LocationLogEntity.toLocationDomain() = com.monitorung.app.domain.model.LocationLog(
        id = id,
        studentId = studentId,
        logTimestamp = logTimestamp,
        isOnCampus = isOnCampus,
        matchesSchedule = matchesSchedule,
        syncStatus = safeSyncStatus(syncStatus),
        latitude = latitude,
        longitude = longitude,
    )

}
