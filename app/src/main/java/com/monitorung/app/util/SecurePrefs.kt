package com.monitorung.app.util

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Factory for [EncryptedSharedPreferences] using AES256-GCM values +
 * AES256-SIV keys, backed by the Android Keystore.
 *
 * Replaces ad-hoc `context.getSharedPreferences(name, MODE_PRIVATE)` calls
 * for state that should NOT live in plaintext on disk — even though
 * `unlock_tracker_prefs` and friends don't store secrets, leaking them
 * gives an attacker a foothold (e.g. confirming app usage patterns, class
 * schedules, unlock counts). Keeping everything in `EncryptedSharedPreferences`
 * also removes the audit smell of having two prefs systems side-by-side.
 *
 * Usage:
 *   val prefs = SecurePrefs.get(context, "monitor_session_prefs")
 *
 * Note: this mirrors the scheme already used in `AppModule.kt` (DB passphrase)
 * and `AuthRepositoryImpl.kt` (auth tokens). Single source of truth for the
 * key scheme so future audits can verify one config instead of three.
 */
object SecurePrefs {

    private val KEY_SCHEME = MasterKey.KeyScheme.AES256_GCM
    private val cache = ConcurrentHashMap<String, SharedPreferences>()

    fun get(context: Context, name: String): SharedPreferences =
        cache.computeIfAbsent(name) {
            val appContext = context.applicationContext
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(KEY_SCHEME)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                name,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
}
