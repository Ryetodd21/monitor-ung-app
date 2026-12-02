package com.monitorung.app.data.local.dao

import androidx.room.*
import com.monitorung.app.data.local.entity.*
import kotlinx.coroutines.flow.Flow

@Dao
interface AppUsageLogDao {
    /**
     * Round 20: the `OnConflictStrategy.REPLACE` here is now load-bearing.
     * The entity declares `@Index(value = ["student_id", "log_date"], unique = true)`,
     * so an INSERT that collides on (student_id, log_date) replaces the existing
     * row. Combined with the [accumulateDay] transaction below, this enforces
     * "one row per student per day" in the local DB - the Android-side mirror
     * of the server's partial UNIQUE INDEX.
     *
     * IMPORTANT: do not call `insert()` directly with a fresh `AppUsageLogEntity`
     * for an existing (student, date) - it overwrites the running counters.
     * Use [accumulateDay] for collector writes; use [insert] only for
     * bulk-import paths that intentionally want to replace the day.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: AppUsageLogEntity): Long

    /** Each new absolute snapshot gets a new ID; old upload ACKs cannot acknowledge it. */
    @Transaction
    suspend fun replaceDay(absolute: AppUsageLogEntity) {
        val existing = getByDate(absolute.studentId, absolute.logDate, absolute.scheduleId)
        if (existing != null && existing.logTimestamp > absolute.logTimestamp) return
        // Delete all matching rows (SQLite UNIQUE treats NULL != NULL for schedule_id = NULL).
        deleteMatchingDay(absolute.studentId, absolute.logDate, absolute.scheduleId)
        insert(absolute)
    }

    @Query("DELETE FROM app_usage_logs WHERE student_id = :studentId AND log_date = :logDate AND ((schedule_id = :scheduleId) OR (schedule_id IS NULL AND :scheduleId IS NULL))")
    suspend fun deleteMatchingDay(studentId: String, logDate: String, scheduleId: String?)

    @Query("SELECT * FROM app_usage_logs WHERE student_id = :studentId AND log_date = :date AND ((schedule_id = :scheduleId) OR (schedule_id IS NULL AND :scheduleId IS NULL)) LIMIT 1")
    suspend fun getByDate(studentId: String, date: String, scheduleId: String?): AppUsageLogEntity?

    /**
     * Satu baris per tanggal (gabungan kelas + luar kelas). Angka memakai MAX karena
     * baris harian (`schedule_id IS NULL`) sudah memuat total hari itu. Status:
     * LOCAL bila hari itu tidak punya baris kelas (tidak pernah dikirim ke server).
     */
    @Query("""
        SELECT
            MAX(id) AS id,
            student_id,
            log_date,
            MAX(log_timestamp) AS log_timestamp,
            MAX(total_screen_time_minutes) AS total_screen_time_minutes,
            MAX(social_media_time_minutes) AS social_media_time_minutes,
            MAX(game_time_minutes) AS game_time_minutes,
            MAX(other_app_time_minutes) AS other_app_time_minutes,
            MAX(unlock_count) AS unlock_count,
            MAX(used_during_class) AS used_during_class,
            NULL AS schedule_id,
            NULL AS device_id,
            NULL AS idempotency_key,
            CASE
                WHEN SUM(schedule_id IS NOT NULL AND sync_status = 'PENDING') > 0 THEN 'PENDING'
                WHEN SUM(schedule_id IS NOT NULL) > 0 THEN 'SYNCED'
                ELSE 'LOCAL'
            END AS sync_status
        FROM app_usage_logs
        WHERE student_id = :studentId
        GROUP BY student_id, log_date
        ORDER BY log_date DESC
        LIMIT :limit
    """)
    fun getRecent(studentId: String, limit: Int = 30): Flow<List<AppUsageLogEntity>>

    /**
     * Cumulative day totals across every collection row for a single
     * (studentId, date). Round 20 - with single-row-per-day, the SUM collapses
     * to the single row's value. Kept as SUM/MAX for safety so a partial-failed
     * migration (which left multiple rows per day) still produces correct totals.
     */
    /**
     * Total harian. Memakai MAX, bukan SUM: baris per-kelas dan baris harian
     * (tanpa jadwal) sama-sama memuat total pemakaian hari itu, jadi SUM akan
     * menghitung dua kali. MAX juga benar untuk sisa baris lama dari migrasi
     * yang belum rapi.
     */
    @Query("""
        SELECT
            COALESCE(MAX(total_screen_time_minutes), 0) AS total_screen_time_minutes,
            COALESCE(MAX(social_media_time_minutes), 0) AS social_media_time_minutes,
            COALESCE(MAX(game_time_minutes), 0) AS game_time_minutes,
            COALESCE(MAX(other_app_time_minutes), 0) AS other_app_time_minutes,
            COALESCE(MAX(unlock_count), 0) AS unlock_count,
            MAX(CASE WHEN used_during_class = 1 THEN 1 ELSE 0 END) AS used_during_class
        FROM app_usage_logs
        WHERE student_id = :studentId AND log_date = :date
    """)
    fun getDayTotals(studentId: String, date: String): Flow<DayTotalsProjection>

    /**
     * Hanya baris per kelas yang dikirim ke server. Baris harian
     * (`schedule_id IS NULL`) adalah ringkasan gabungan untuk tampilan lokal.
     */
    @Query("SELECT * FROM app_usage_logs WHERE student_id = :studentId AND sync_status = 'PENDING' AND schedule_id IS NOT NULL LIMIT :limit")
    suspend fun getPending(studentId: String, limit: Int = 100): List<AppUsageLogEntity>

    @Query("SELECT COUNT(*) FROM app_usage_logs WHERE student_id = :studentId AND sync_status = 'PENDING' AND schedule_id IS NOT NULL")
    suspend fun getPendingCount(studentId: String): Int

    @Query("SELECT COUNT(*) FROM app_usage_logs WHERE student_id = :studentId AND sync_status = 'PENDING' AND schedule_id IS NOT NULL")
    fun observePendingCount(studentId: String): Flow<Int>

    @Transaction
    suspend fun markSynced(snapshots: List<AppUsageLogEntity>) {
        snapshots.forEach { sent ->
            if (getByDate(sent.studentId, sent.logDate, sent.scheduleId) == sent) {
                markSyncedIds(listOf(sent.id))
            }
        }
    }

    @Query("UPDATE app_usage_logs SET sync_status = 'SYNCED' WHERE id IN (:ids)")
    suspend fun markSyncedIds(ids: List<Long>)

    @Query("DELETE FROM app_usage_logs WHERE :studentId IS NULL OR student_id = :studentId")
    suspend fun deleteAll(studentId: String? = null)

    /**
     * Ringkasan 30 hari: total per hari diambil dulu (MAX per tanggal, sama
     * dengan [getDayTotals]) lalu dijumlahkan. SUM langsung atas semua baris
     * menghitung waktu kelas dua kali (baris kelas + baris harian).
     * [fromDate] adalah tanggal WITA `yyyy-MM-dd`.
     */
    @Query("""
        SELECT
            COUNT(*) AS active_days,
            COALESCE(SUM(day_total), 0) AS total_screen_time_minutes,
            COALESCE(SUM(day_social), 0) AS social_media_time_minutes,
            COALESCE(SUM(day_game), 0) AS game_time_minutes,
            COALESCE(MAX(day_unlock), 0) AS max_unlock_count,
            COALESCE(SUM(day_in_class), 0) AS used_during_class
        FROM (
            SELECT
                MAX(total_screen_time_minutes) AS day_total,
                MAX(social_media_time_minutes) AS day_social,
                MAX(game_time_minutes) AS day_game,
                MAX(unlock_count) AS day_unlock,
                MAX(used_during_class) AS day_in_class
            FROM app_usage_logs
            WHERE student_id = :studentId AND log_date >= :fromDate
            GROUP BY log_date
        )
    """)
    fun get30DayAggregate(studentId: String, fromDate: String): Flow<DayAggregateProjection>
}

@Dao
interface LocationLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: LocationLogEntity): Long

    @Query("SELECT * FROM location_logs WHERE student_id = :studentId AND sync_status = 'PENDING' LIMIT :limit")
    suspend fun getPending(studentId: String, limit: Int = 100): List<LocationLogEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM location_logs WHERE student_id = :studentId AND campus_id = :campusId AND log_timestamp >= :from AND log_timestamp < :to AND is_on_campus = 1)")
    suspend fun hasCampusPresence(studentId: String, campusId: String, from: Long, to: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM location_logs WHERE student_id = :studentId AND schedule_id = :scheduleId AND log_timestamp >= :from AND log_timestamp < :to AND matches_schedule = 1)")
    suspend fun hasSchedulePresence(studentId: String, scheduleId: String, from: Long, to: Long): Boolean

    @Query("SELECT COUNT(*) FROM location_logs WHERE student_id = :studentId AND sync_status = 'PENDING'")
    suspend fun getPendingCount(studentId: String): Int

    @Query("SELECT COUNT(*) FROM location_logs WHERE student_id = :studentId AND sync_status = 'PENDING'")
    fun observePendingCount(studentId: String): Flow<Int>

    @Query("UPDATE location_logs SET sync_status = 'SYNCED' WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<Long>)

    /**
     * Most-recent location entries for a student. Used by HomeScreen to
     * surface a "lokasi terakhir" indicator (when was geofence last
     * checked, was the student on campus) so users can see the location
     * pipeline is actually running.
     */
    @Query("SELECT * FROM location_logs WHERE student_id = :studentId ORDER BY log_timestamp DESC LIMIT :limit")
    fun getRecent(studentId: String, limit: Int): Flow<List<LocationLogEntity>>

    @Query("SELECT COUNT(*) FROM location_logs WHERE student_id = :studentId AND log_timestamp >= :startMs AND log_timestamp < :endMs")
    fun observeDayCount(studentId: String, startMs: Long, endMs: Long): Flow<Int>

    @Query("DELETE FROM location_logs WHERE sync_status = 'SYNCED' AND log_timestamp < :cutoffMs")
    suspend fun deleteOldSynced(cutoffMs: Long)

    @Query("DELETE FROM location_logs WHERE :studentId IS NULL OR student_id = :studentId")
    suspend fun deleteAll(studentId: String? = null)
}

@Dao
interface ScheduleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(schedules: List<ScheduleEntity>)

    @Query("SELECT * FROM schedules WHERE student_id = :studentId ORDER BY day_of_week, start_time")
    fun getAll(studentId: String): Flow<List<ScheduleEntity>>

    @Query("SELECT * FROM schedules WHERE student_id = :studentId AND day_of_week = :dayOfWeek ORDER BY start_time")
    fun getByDay(studentId: String, dayOfWeek: Int): Flow<List<ScheduleEntity>>

    @Query("SELECT * FROM schedules WHERE student_id = :studentId AND id = :id LIMIT 1")
    suspend fun getById(studentId: String, id: String): ScheduleEntity?

    @Query("DELETE FROM schedules WHERE student_id = :studentId")
    suspend fun deleteAll(studentId: String)

    @Query("DELETE FROM schedules WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM schedules")
    suspend fun deleteAllTables()

    /**
     * Atomically replace [studentId]'s schedule set in a single transaction.
     * Without `@Transaction` the two DAO calls could straddle a process kill
     * and leave the user with zero schedules until the next refresh succeeds.
     */
    @Transaction
    suspend fun replaceAllForStudent(studentId: String, schedules: List<ScheduleEntity>) {
        deleteAll(studentId)
        insertAll(schedules)
    }
}

