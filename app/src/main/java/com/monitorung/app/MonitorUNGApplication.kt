package com.monitorung.app

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.monitorung.app.data.lock.UnlockTracker
import com.monitorung.app.receiver.UnlockReceiver
import com.monitorung.app.service.ensureNotificationChannels
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class MonitorUNGApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var unlockTracker: UnlockTracker

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        registerUnlockReceiver()
    }

    private fun registerUnlockReceiver() {
        registerReceiver(UnlockReceiver(unlockTracker), IntentFilter(Intent.ACTION_USER_PRESENT))
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
