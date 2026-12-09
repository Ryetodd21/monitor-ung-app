package com.monitorung.app.service

import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder
import com.monitorung.app.R
import com.monitorung.app.data.push.MqttPushClient
import com.monitorung.app.domain.model.ClassSession
import com.monitorung.app.domain.model.MonitoringState
import com.monitorung.app.util.SecurePrefs
import com.monitorung.app.util.SessionPrefsKeys
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class SmartMonitoringService : Service() {

    @Inject
    lateinit var monitoringManager: SmartMonitoringManager

    @Inject
    lateinit var mqttPushClient: MqttPushClient

    companion object {
        const val ACTION_START = "com.monitorung.app.START_SMART_SERVICE"
        const val ACTION_STOP = "com.monitorung.app.STOP_SMART_SERVICE"

        /**
         * Android 12+ menolak memulai FGS dari latar belakang
         * (ForegroundServiceStartNotAllowedException) dan Android 14+ menolak FGS
         * bertipe location tanpa izin lokasi aktif (SecurityException). Jangan
         * biarkan worker/receiver crash; monitoring in-process tetap berjalan.
         * @return true bila service berhasil diminta.
         */
        fun tryStart(context: android.content.Context): Boolean {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.ACCESS_COARSE_LOCATION,
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return false
            val intent = Intent(context, SmartMonitoringService::class.java).apply { action = ACTION_START }
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException extends IllegalStateException.
                android.util.Log.w("SmartMonitoringService", "FGS start denied: ${e.javaClass.simpleName}")
                false
            } catch (e: SecurityException) {
                android.util.Log.w("SmartMonitoringService", "FGS start denied: ${e.javaClass.simpleName}")
                false
            }
        }
    }

    private val sessionPrefs: SharedPreferences by lazy {
        // Persisted via EncryptedSharedPreferences — class schedule (course
        // name, room, time) is sensitive enough to deserve the same treatment
        // as auth tokens. See SecurePrefs.kt for the AES256-GCM scheme.
        SecurePrefs.get(applicationContext, SessionPrefsKeys.PREFS_NAME)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                monitoringManager.stopMonitoring(stopHostService = false)
                mqttPushClient.stop()
                stopGracefully()
                return START_NOT_STICKY
            }
            else -> {
                val savedSession = getSavedSession()
                if (savedSession != null) {
                    mqttPushClient.start()
                    val state = try {
                        MonitoringState.valueOf(
                            sessionPrefs.getString(SessionPrefsKeys.KEY_STATE, "IN_CLASS") ?: "IN_CLASS"
                        )
                    } catch (e: Exception) {
                        MonitoringState.IN_CLASS
                    }
                    if (state == MonitoringState.OUTSIDE_CLASS) {
                        monitoringManager.setOutsideClass(savedSession)
                    } else {
                        monitoringManager.startClassMonitoring(savedSession)
                    }
                    // Promote this Service to real foreground using the notification the manager just built.
                    // Without this call Android (API 26+) kills the service after the startForegroundService() deadline.
                    val notification = monitoringManager.currentNotification.value
                    val promoted = notification != null && try {
                        startForeground(SmartMonitoringManager.NOTIFICATION_ID_FOREGROUND, notification)
                        true
                    } catch (e: SecurityException) {
                        // Android 14+: izin lokasi tidak aktif saat ini. Monitoring tetap
                        // berjalan in-process; hanya anchor foreground yang batal.
                        android.util.Log.w("SmartMonitoringService", "startForeground denied: ${e.javaClass.simpleName}")
                        false
                    }
                    if (!promoted) {
                        stopGracefully()
                        return START_NOT_STICKY
                    }
                } else {
                    // No active session to restore — promote briefly before stopping to avoid Android 12+ crash.
                    stopGracefully()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    /** Android 12+ throws ForegroundServiceDidNotStartInTimeException if stopSelf() runs before startForeground(). */
    private fun stopGracefully() {
        val minimalNotification = NotificationCompat.Builder(
            this,
            SmartMonitoringManager.NOTIFICATION_CHANNEL_MONITORING,
        )
            .setContentTitle("Monitor UNG")
            .setContentText("Menyelesaikan pemantauan...")
            .setSmallIcon(R.drawable.ic_notif_monitorung)
            .setColor(ContextCompat.getColor(this, R.color.notif_brand_blue))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            startForeground(SmartMonitoringManager.NOTIFICATION_ID_FOREGROUND, minimalNotification)
        } catch (_: SecurityException) {
            // Permission revoked on Android 14+ — still stop safely.
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Restart service after user swipes app away — session state is persisted
        // via SmartMonitoringManager and will be restored in onStartCommand.
        // Guard first: without an active session the restart calls stopSelf() in
        // <5s, which on Android 12+ throws ForegroundServiceDidNotStartInTime
        // and crashes the app. Same guard BootReceiver already uses.
        if (getSavedSession() == null) {
            super.onTaskRemoved(rootIntent)
            return
        }
        tryStart(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Hanya hentikan manager/MQTT bila tidak ada sesi baru yang aktif (mencegah stopService kelas lama mematikan kelas berurutan).
        if (monitoringManager.status.value.state == MonitoringState.IDLE) {
            monitoringManager.destroy()
            mqttPushClient.stop()
        }
        super.onDestroy()
    }

    private fun getSavedSession(): ClassSession? {
        val scheduleId = sessionPrefs.getString(SessionPrefsKeys.KEY_SID, null) ?: return null
        val endTs = sessionPrefs.getLong(SessionPrefsKeys.KEY_END_TS, 0L)
        if (endTs > 0 && System.currentTimeMillis() >= endTs) {
            sessionPrefs.edit {
                clear()
            }
            // The class window already closed. Clear the foreground notification —
            // otherwise it stays visible after stopSelf() because the manager's
            // _currentNotification was set by the previous startClassMonitoring().
            monitoringManager.clearForegroundNotification()
            return null
        }
        return ClassSession(
            scheduleId = scheduleId,
            startTimestamp = sessionPrefs.getLong(SessionPrefsKeys.KEY_START_TS, 0L),
            endTimestamp = endTs,
            courseName = sessionPrefs.getString(SessionPrefsKeys.KEY_COURSE, "") ?: "",
            room = sessionPrefs.getString(SessionPrefsKeys.KEY_ROOM, "") ?: "",
            dayOfWeek = sessionPrefs.getInt(SessionPrefsKeys.KEY_DOW, 1),
            startTime = sessionPrefs.getString(SessionPrefsKeys.KEY_START_TIME, "") ?: "",
            endTime = sessionPrefs.getString(SessionPrefsKeys.KEY_END_TIME, "") ?: "",
            campusId = sessionPrefs.getString(SessionPrefsKeys.KEY_CAMPUS_ID, null),
        )
    }
}
