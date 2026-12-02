package com.monitorung.app.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private val WITA_ZONE: ZoneId = ZoneId.of("Asia/Makassar")
private val witaDateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val witaDateTick = MutableStateFlow(LocalDate.now(WITA_ZONE))

private val sharedWitaDateFlow: StateFlow<LocalDate> = merge(
    witaDateTick,
    flow {
        while (true) {
            val now = ZonedDateTime.now(WITA_ZONE)
            val today = now.toLocalDate()
            witaDateTick.value = today
            emit(today)
            val nextMidnight = today.plusDays(1).atStartOfDay(WITA_ZONE).plusSeconds(1)
            delay(Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1_000L))
        }
    },
).stateIn(witaDateScope, SharingStarted.WhileSubscribed(5_000L), LocalDate.now(WITA_ZONE))

/** Sinkronkan tanggal bisnis WITA segera saat Activity resume (delay berhenti selama Doze). */
fun refreshWitaDate() {
    witaDateTick.value = LocalDate.now(WITA_ZONE)
}

/**
 * Tanggal bisnis WITA yang ikut berganti saat tengah malam atau resume sesudah Doze.
 */
fun witaDateFlow(): Flow<LocalDate> = sharedWitaDateFlow
