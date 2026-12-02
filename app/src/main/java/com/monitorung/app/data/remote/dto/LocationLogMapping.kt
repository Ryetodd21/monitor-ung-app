package com.monitorung.app.data.remote.dto

import com.monitorung.app.data.local.entity.LocationLogEntity
import java.time.Instant

internal fun locationRecordedAt(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()

internal fun LocationLogEntity.toDto() = LocationLogDto(
    clientId = "location:$id",
    // Raw recorded_at is part of the server dedup key, including for pre-upgrade retries.
    recordedAt = recordedAt,
    latitude = latitude ?: 0.0,
    longitude = longitude ?: 0.0,
    campusId = campusId,
    isOnCampus = isOnCampus,
    matchesSchedule = matchesSchedule,
    scheduleId = scheduleId,
)
