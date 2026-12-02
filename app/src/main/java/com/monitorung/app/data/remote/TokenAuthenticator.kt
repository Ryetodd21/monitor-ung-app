package com.monitorung.app.data.remote

import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import com.monitorung.app.BuildConfig
import com.monitorung.app.data.remote.api.MonitorUNGApi
import com.monitorung.app.data.remote.dto.RefreshTokenRequest
import com.monitorung.app.di.NetworkModule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.google.gson.GsonBuilder
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OkHttp [Authenticator] that catches HTTP 401 responses, exchanges the saved
 * refresh token for a new access token, and retries the original request once.
 *
 * Why an `Authenticator` and not an `Interceptor`:
 * - OkHttp calls `Authenticator` AFTER all interceptors run and ONLY when the
 *   server returns 401. This guarantees we only refresh when the access token
 *   is actually stale — not on every request.
 * - The pattern is "silent retry": the calling code (Repository / ViewModel)
 *   never sees the 401, just the eventual successful response.
 *
 * Concurrency:
 * - Multiple in-flight requests can hit 401 simultaneously. The `refreshMutex`
 *   ensures only ONE refresh request runs at a time — others wait, then read
 *   the freshly-stored access token and retry with it.
 *
 * Token storage:
 * - Access + refresh tokens are stored in `EncryptedSharedPreferences` by
 *   `AuthRepositoryImpl` (AES256-GCM, backed by Android Keystore). We read
 *   them directly here to avoid a circular dep on `AuthRepository`.
 *
 * Failure modes:
 * - No refresh token saved → return null (caller sees 401, surfaces error).
 * - Refresh 401 clears tokens; transient HTTP/network errors keep the session for retry.
 */
@Singleton
class TokenAuthenticator private constructor(
    private val apiProvider: () -> MonitorUNGApi,
    private val prefsProvider: () -> SharedPreferences,
) : Authenticator {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        apiProvider = { buildRefreshApi() },
        prefsProvider = { com.monitorung.app.util.SecurePrefs.get(context, "secure_prefs") },
    )

    private val refreshMutex = Mutex()

    private val api: MonitorUNGApi by lazy { apiProvider() }

    private val securePrefs: SharedPreferences by lazy { prefsProvider() }

    override fun authenticate(route: Route?, response: Response): Request? {
        // Don't loop forever — if we already retried this request once, give up.
        if (response.request.header(HEADER_RETRY) != null) {
            return null
        }
        // If the failing request didn't use a Bearer token, there's nothing to refresh.
        val authHeader = response.request.header("Authorization") ?: return null
        if (!authHeader.startsWith("Bearer ")) return null
        val sentToken = authHeader.removePrefix("Bearer ").trim()

        // Run the refresh synchronously — OkHttp's Authenticator contract is
        // blocking. Mutex serialises concurrent 401s across all in-flight calls.
        val newToken = runBlocking { refreshAfter(sentToken) }.getOrNull() ?: return null

        return response.request.newBuilder()
            .header("Authorization", "Bearer $newToken")
            .header(HEADER_RETRY, "1")
            .build()
    }

    /**
     * Satu-satunya jalur refresh token (dipakai juga auto-login di
     * AuthRepositoryImpl). Server merotasi refresh token, sehingga dua refresh
     * paralel tanpa mutex bersama membuat salah satunya ditolak 401 dan sesi
     * terhapus. [sentToken] = access token yang ditolak; null berarti paksa refresh.
     */
    suspend fun refreshAfter(sentToken: String?): Result<String> = refreshMutex.withLock {
        // Double-check inside the lock: another caller may have already
        // refreshed while we were waiting. If the current access token
        // differs from the one that was sent, just use it.
        val currentToken = securePrefs.getString(KEY_ACCESS_TOKEN, null)
        if (sentToken != null && currentToken != null && currentToken != sentToken) {
            return@withLock Result.success(currentToken)
        }
        val refreshToken = securePrefs.getString(KEY_REFRESH_TOKEN, null)
            ?: return@withLock Result.failure(Exception("No refresh token"))
        try {
            val resp = api.refreshToken(RefreshTokenRequest(refreshToken))
            if (!resp.isSuccessful) {
                if (resp.code() == 401 || resp.code() == 403) {
                    securePrefs.edit {
                        remove("last_server_validation")
                    }
                }
                if (resp.code() == 401) clearStoredTokens()
                return@withLock Result.failure(retrofit2.HttpException(resp))
            }
            val body = resp.body()
                ?: return@withLock Result.failure(Exception("Refresh token response body is empty"))
            // Server rotates the refresh token on every /api/auth/refresh
            // call (old Token row is deleted, new one is issued) — persist
            // the rotated refresh token or the next refresh hits 401.
            securePrefs.edit {
                putString(KEY_ACCESS_TOKEN, body.accessToken)
                putString(KEY_REFRESH_TOKEN, body.refreshToken)
                putLong("last_server_validation", System.currentTimeMillis())
            }
            Result.success(body.accessToken)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun clearStoredTokens() {
        securePrefs.edit {
            remove(KEY_ACCESS_TOKEN)
            remove(KEY_REFRESH_TOKEN)
        }
    }

    companion object {
        internal const val HEADER_RETRY = "X-Token-Retry"
        internal const val KEY_ACCESS_TOKEN = "access_token"
        internal const val KEY_REFRESH_TOKEN = "refresh_token"

        internal fun forTest(api: MonitorUNGApi, prefs: SharedPreferences): TokenAuthenticator =
            TokenAuthenticator({ api }, { prefs })

        private fun buildRefreshApi(): MonitorUNGApi {
            val refreshBuilder = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
            if (BuildConfig.CERTIFICATE_PINNING_ENABLED) {
                refreshBuilder.certificatePinner(NetworkModule.buildCertificatePinner())
            }
            return Retrofit.Builder()
                .baseUrl(BuildConfig.API_BASE_URL)
                .client(refreshBuilder.build())
                .addConverterFactory(
                    GsonConverterFactory.create(
                        GsonBuilder().serializeNulls().setStrictness(com.google.gson.Strictness.LENIENT).create()
                    )
                )
                .build()
                .create(MonitorUNGApi::class.java)
        }
    }
}
