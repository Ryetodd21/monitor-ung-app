package com.monitorung.app.data.remote

import android.content.SharedPreferences
import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import com.monitorung.app.data.remote.api.MonitorUNGApi
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class TokenAuthenticatorBehaviorTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val refreshCalls = AtomicInteger(0)
    @Volatile private var refreshStatus = 200
    @Volatile private var refreshBody =
        """{"access_token":"new-access","refresh_token":"new-refresh","token_type":"bearer"}"""

    @Before
    fun setUp() {
        refreshCalls.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/auth/refresh") { ex ->
            refreshCalls.incrementAndGet()
            val bytes = refreshBody.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(refreshStatus, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/protected") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            val (code, body) = if (auth == "Bearer new-access") {
                200 to """{"ok":true}"""
            } else {
                401 to """{"detail":"Not authenticated"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/always-401") { ex ->
            val bytes = """{"detail":"Unauthorized"}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(401, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun newApi(): MonitorUNGApi = Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(OkHttpClient.Builder().build())
        .addConverterFactory(
            GsonConverterFactory.create(
                GsonBuilder().serializeNulls().setStrictness(Strictness.LENIENT).create()
            )
        )
        .build()
        .create(MonitorUNGApi::class.java)

    @Test
    fun `401 rotates refresh token once and retries request with new access token`() {
        val prefs = InMemoryPrefs(
            TokenAuthenticator.KEY_ACCESS_TOKEN to "stale-access",
            TokenAuthenticator.KEY_REFRESH_TOKEN to "old-refresh",
        )
        val auth = TokenAuthenticator.forTest(newApi(), prefs)
        val client = OkHttpClient.Builder().authenticator(auth).build()

        val resp = client.newCall(
            Request.Builder()
                .url("${baseUrl}api/protected")
                .header("Authorization", "Bearer stale-access")
                .build()
        ).execute()

        assertEquals(200, resp.code)
        assertEquals(1, refreshCalls.get())
        assertEquals("new-access", prefs.getString(TokenAuthenticator.KEY_ACCESS_TOKEN, null))
        assertEquals("new-refresh", prefs.getString(TokenAuthenticator.KEY_REFRESH_TOKEN, null))
        assertTrue(prefs.getLong("last_server_validation", 0L) > 0L)
    }

    @Test
    fun `401 from refresh clears tokens while 429 and 503 preserve session`() = runBlocking {
        for (transientCode in listOf(429, 503)) {
            refreshStatus = transientCode
            refreshBody = """{"detail":"temporary"}"""
            val prefs = InMemoryPrefs(
                TokenAuthenticator.KEY_ACCESS_TOKEN to "old-access",
                TokenAuthenticator.KEY_REFRESH_TOKEN to "still-valid-refresh",
            )
            val auth = TokenAuthenticator.forTest(newApi(), prefs)
            val res = auth.refreshAfter("old-access")
            assertTrue("HTTP $transientCode must fail refresh", res.isFailure)
            assertEquals("old-access", prefs.getString(TokenAuthenticator.KEY_ACCESS_TOKEN, null))
            assertEquals("still-valid-refresh", prefs.getString(TokenAuthenticator.KEY_REFRESH_TOKEN, null))
        }

        refreshStatus = 401
        refreshBody = """{"detail":"Refresh token expired or revoked"}"""
        val prefs = InMemoryPrefs(
            TokenAuthenticator.KEY_ACCESS_TOKEN to "old-access",
            TokenAuthenticator.KEY_REFRESH_TOKEN to "revoked-refresh",
            "last_server_validation" to 12345L,
        )
        val auth = TokenAuthenticator.forTest(newApi(), prefs)
        val res = auth.refreshAfter("old-access")
        assertTrue(res.isFailure)
        assertNull(prefs.getString(TokenAuthenticator.KEY_ACCESS_TOKEN, null))
        assertNull(prefs.getString(TokenAuthenticator.KEY_REFRESH_TOKEN, null))
        assertEquals(0L, prefs.getLong("last_server_validation", 0L))
    }

    @Test
    fun `retry header stops infinite 401 loop and mutex deduplicates concurrent refreshes`() = runBlocking {
        val prefs = InMemoryPrefs(
            TokenAuthenticator.KEY_ACCESS_TOKEN to "stale-access",
            TokenAuthenticator.KEY_REFRESH_TOKEN to "old-refresh",
        )
        val auth = TokenAuthenticator.forTest(newApi(), prefs)

        // Concurrent refresh callers sharing the same rejected access token must hit /refresh once.
        val results = (1..5).map { async { auth.refreshAfter("stale-access") } }.awaitAll()
        assertTrue(results.all { it.getOrNull() == "new-access" })
        assertEquals(1, refreshCalls.get())

        // Endpoint returning 401 even after retry must stop after 1 retry (no infinite loop).
        refreshCalls.set(0)
        val client = OkHttpClient.Builder().authenticator(auth).build()
        val resp = client.newCall(
            Request.Builder()
                .url("${baseUrl}api/always-401")
                .header("Authorization", "Bearer new-access")
                .build()
        ).execute()
        assertEquals(401, resp.code)
        assertEquals(1, refreshCalls.get())
    }
}

private class InMemoryPrefs(vararg initial: Pair<String, Any>) : SharedPreferences {
    private val map = ConcurrentHashMap<String, Any>().apply { initial.forEach { (k, v) -> put(k, v) } }

    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clear = false
        override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
        override fun putStringSet(k: String?, v: MutableSet<String>?) = this
        override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
        override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
        override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
        override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
        override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) map.clear()
            pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }
    }
}
