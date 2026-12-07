package com.monitorung.app.service

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import com.monitorung.app.data.local.dao.AppUsageLogDao
import com.monitorung.app.data.local.dao.LocationLogDao
import com.monitorung.app.data.local.entity.AppUsageLogEntity
import com.monitorung.app.data.local.entity.LocationLogEntity
import com.monitorung.app.data.remote.api.MonitorUNGApi
import com.monitorung.app.domain.repository.AuthRepository
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DataSyncMutexTest {

    private lateinit var server: HttpServer
    private lateinit var api: MonitorUNGApi
    private lateinit var filesDir: File
    private val inFlight = AtomicInteger(0)
    private val maxConcurrent = AtomicInteger(0)
    private val postCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("sync-mutex-test").toFile()
        inFlight.set(0)
        maxConcurrent.set(0)
        postCalls.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/logs/batch") { ex ->
            val current = inFlight.incrementAndGet()
            maxConcurrent.updateAndGet { prev -> maxOf(prev, current) }
            postCalls.incrementAndGet()
            Thread.sleep(60)
            inFlight.decrementAndGet()
            val body = """{"idempotency_key":"k","status":"processed","processed_count":1,"synced_client_ids":["usage:1"]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/"
        api = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().serializeNulls().setStrictness(Strictness.LENIENT).create()))
            .build()
            .create(MonitorUNGApi::class.java)
    }

    @After
    fun tearDown() {
        server.stop(0)
        filesDir.deleteRecursively()
    }

    @Test
    fun `concurrent syncPendingBatches callers serialize and do not double upload`() = runBlocking {
        var row = AppUsageLogEntity(
            id = 1L, studentId = "stu-1", logDate = "2026-12-03", logTimestamp = 100L,
            totalScreenTimeMinutes = 15, socialMediaTimeMinutes = 5, gameTimeMinutes = 0,
            otherAppTimeMinutes = 10, unlockCount = 2, usedDuringClass = true, scheduleId = "sched-1",
        )
        val prefs = inMemoryPrefs()
        val tempDir = filesDir
        val context: Context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val auth = Proxy.newProxyInstance(AuthRepository::class.java.classLoader, arrayOf(AuthRepository::class.java)) { _, m, _ ->
            when (m.name) {
                "awaitStudentId" -> "stu-1"
                "getAccessToken" -> "tok"
                else -> error("Unexpected Auth.${m.name}")
            }
        } as AuthRepository
        val usageDao = Proxy.newProxyInstance(AppUsageLogDao::class.java.classLoader, arrayOf(AppUsageLogDao::class.java)) { _, m, args ->
            when (m.name) {
                "getPending" -> if (row.syncStatus == "PENDING") listOf(row) else emptyList()
                "getPendingCount" -> if (row.syncStatus == "PENDING") 1 else 0
                "markSynced" -> {
                    @Suppress("UNCHECKED_CAST")
                    val sent = args?.get(0) as? List<AppUsageLogEntity> ?: emptyList()
                    if (sent.any { it.id == row.id }) row = row.copy(syncStatus = "SYNCED")
                    Unit
                }
                else -> error("Unexpected AppUsageLogDao.${m.name}")
            }
        } as AppUsageLogDao
        val locDao = Proxy.newProxyInstance(LocationLogDao::class.java.classLoader, arrayOf(LocationLogDao::class.java)) { _, m, _ ->
            when (m.name) {
                "getPending" -> emptyList<LocationLogEntity>()
                "getPendingCount" -> 0
                "markSynced" -> Unit
                else -> error("Unexpected LocationLogDao.${m.name}")
            }
        } as LocationLogDao

        val outcomes = listOf(
            async(Dispatchers.IO) { syncPendingBatches(context, api, auth, usageDao, locDao, deviceId = "dev-test") },
            async(Dispatchers.IO) { syncPendingBatches(context, api, auth, usageDao, locDao, deviceId = "dev-test") },
        ).awaitAll()

        assertEquals(1, maxConcurrent.get())
        assertEquals(1, postCalls.get())
        assertTrue(outcomes.all { it is BatchSyncOutcome.Synced && !it.remaining })
    }

    private fun inMemoryPrefs(): SharedPreferences {
        val map = ConcurrentHashMap<String, Any>()
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, m, args ->
            when (m.name) {
                "edit" -> Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, em, eargs ->
                    when (em.name) {
                        "putLong" -> { map[eargs[0] as String] = eargs[1] as Long; proxy }
                        "apply", "commit" -> true
                        else -> proxy
                    }
                }
                "getLong" -> map[args[0] as String] as? Long ?: (args[1] as Long)
                else -> null
            }
        } as SharedPreferences
    }
}
