package com.monitorung.app.util

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process

/**
 * Izin Usage Access dibaca dari AppOps. "queryUsageStats kosong" tidak bisa
 * dipakai sebagai tanda izin tidak ada: perangkat baru juga mengembalikan daftar kosong.
 */
fun hasUsageStatsPermission(context: Context): Boolean {
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    } else {
        @Suppress("DEPRECATION")
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    }
    if (mode == AppOpsManager.MODE_ALLOWED) return true
    // Sebagian OEM mengembalikan MODE_DEFAULT; anggap diberikan bila ada data.
    if (mode != AppOpsManager.MODE_DEFAULT) return false
    val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return false
    val now = System.currentTimeMillis()
    return runCatching {
        usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 86_400_000L, now).isNotEmpty()
    }.getOrDefault(false)
}
