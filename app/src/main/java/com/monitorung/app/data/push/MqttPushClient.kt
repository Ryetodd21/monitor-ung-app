package com.monitorung.app.data.push

import android.util.Log
import com.google.gson.Gson
import com.monitorung.app.BuildConfig
import com.monitorung.app.domain.repository.CampusConfigRepository
import com.monitorung.app.domain.repository.AuthRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MQTT push client — subscribes to `dashboard/broadcast` on the broker URL
 * fetched from the server. Plain Java client (no `MqttAndroidClient`) because
 * the lifecycle is managed by the application scope, not an Android Service.
 *
 * Events arrive as JSON envelopes with shape `{event: string, ...payload}`.
 * The `_events` `SharedFlow` emits one parsed envelope per inbound message —
 * UI / ViewModels can filter by event name without parsing twice.
 *
 * Auto-reconnects with exponential backoff up to 30s. Initial connect uses
 * `cleanSession=true` so the broker doesn't queue messages while offline
 * (which would flood the client on reconnect).
 */
@Singleton
class MqttPushClient @Inject constructor(
    private val campusConfigRepository: CampusConfigRepository,
    private val authRepository: AuthRepository,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val gson = Gson()

    private val _events = MutableSharedFlow<MqttEvent>(
        replay = 0,
        extraBufferCapacity = 32,
    )
    val events: SharedFlow<MqttEvent> = _events.asSharedFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    @Volatile private var client: MqttAsyncClient? = null
    @Volatile private var running = false
    private var loopJob: Job? = null
    internal val pendingByTopic = ConcurrentHashMap<String, String>()

    /** Publish latest payload per topic; queues while connecting or temporarily offline. */
    fun publish(topic: String, payload: String) {
        if (!running) return
        val c = client
        if (c == null || !c.isConnected) {
            pendingByTopic[topic] = payload
            return
        }
        sendSigned(c, topic, payload)
    }

    private fun sendSigned(c: MqttAsyncClient, topic: String, payload: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (!running || client !== c || !c.isConnected) {
                    if (running) pendingByTopic.putIfAbsent(topic, payload)
                    return@runCatching
                }
                val token = authRepository.getRefreshToken()?.takeIf { it.isNotBlank() }
                    ?: return@runCatching
                val sentAt = System.currentTimeMillis() / 1000
                val envelope = gson.toJson(mapOf(
                    "payload" to payload,
                    "sent_at" to sentAt,
                    "signature" to mqttSignature(topic, payload, sentAt, token),
                ))
                val msg = MqttMessage(envelope.toByteArray(Charsets.UTF_8))
                msg.qos = 1
                c.publish(topic, msg)
                if (BuildConfig.DEBUG) Log.d(TAG, "telemetry published")
            }.onFailure {
                if (running) pendingByTopic.putIfAbsent(topic, payload)
                Log.w(TAG, "publish failed ($topic): ${it.message}")
            }
        }
    }

    /**
     * Start the background subscriber. Idempotent — second call while running
     * is a no-op. Called from `SmartMonitoringService.onStartCommand()` when
     * the user is authenticated AND the feature is enabled in settings.
     *
     * Round 27: auto-fallback to VPS mosquitto. The retry loop tries primary
     * first; after three consecutive failures, it switches
     * to the fallback URL (VPS). Once a connection (any) succeeds, the next
     * outage starts at primary again — this prevents the client from staying
     * pinned to a degraded fallback forever.
     */
    @Synchronized
    fun start() {
        if (running) return
        running = true
        // Loop lama (sebelum stop()) bisa masih tertahan di delay; batalkan agar
        // tidak ada dua loop koneksi berjalan bersamaan.
        loopJob?.cancel()
        loopJob = scope.launch {
            val retry = MqttRetryPolicy()
            // Retry loop with exponential backoff. The broker URL can change
            // (admin updated `campus.mqtt_broker_url`), so re-read each cycle.
            while (running) {
                val fallbackUrl = try {
                    campusConfigRepository.getMqttBrokerUrlFallback()
                } catch (_: Exception) { "" }
                val usingFallback = retry.useFallback(fallbackUrl)
                val brokerUrl = if (usingFallback) {
                    fallbackUrl
                } else {
                    try {
                        campusConfigRepository.getMqttBrokerUrl()
                    } catch (_: Exception) { null }
                }
                if (brokerUrl.isNullOrBlank()) {
                    delay(retry.nextDelayMillis())
                    continue
                }
                var cycleClient: MqttAsyncClient? = null
                try {
                    val lost = CompletableDeferred<Unit>()
                    cycleClient = connectAndSubscribe(brokerUrl, lost)
                    retry.connected()
                    // Tunggu callback connectionLost, bukan polling isConnected tiap 2 detik.
                    lost.await()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "connect cycle failed (broker=$brokerUrl, usingFallback=$usingFallback): ${e.message}")
                    if (usingFallback) retry.fallbackFailed() else retry.primaryFailed()
                } finally {
                    // Siklus berikutnya membuat klien baru; tutup yang lama (juga saat
                    // dibatalkan stop()) agar tidak tertinggal tetap terhubung.
                    closeClient(cycleClient ?: pendingClient)
                }
                if (!running) return@launch
                delay(retry.nextDelayMillis())
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        loopJob?.cancel()
        loopJob = null
        pendingByTopic.clear()
        closeClient(client)
        closeClient(pendingClient)
        _isConnected.value = false
    }

    /** Klien yang sedang connect; belum dipublikasikan ke [client] untuk publish(). */
    @Volatile private var pendingClient: MqttAsyncClient? = null

    private fun closeClient(c: MqttAsyncClient?) {
        if (c == null) return
        if (client === c) {
            client = null
            _isConnected.value = false
        }
        if (pendingClient === c) pendingClient = null
        try {
            if (c.isConnected) c.disconnectForcibly(0, 1_000)
        } catch (_: Exception) {}
        try {
            c.close(true)
        } catch (_: Exception) {}
    }

    private suspend fun connectAndSubscribe(
        brokerUrl: String,
        lost: CompletableDeferred<Unit>,
    ): MqttAsyncClient {
        // Round 26 (P1) — WSS scheme + path:
        // The server returns `wss://mqtt.monitorterop.my.id/mqtt`. For WSS, we
        // MUST pass the full URI including the path (`/mqtt`) to MqttAsyncClient.
        // MqttClient silently drops the path — without it the WebSocket upgrade
        // reaches the FastAPI /mqtt proxy but the CONNECT never reaches mosquitto.
        // MqttAsyncClient.accepts the full URI (scheme + host + port + path) and
        // includes it in the WebSocket HTTP upgrade request. MqttClient extends
        // MqttAsyncClient so setCallback() still works.
        val rawScheme = brokerUrl.substringBefore("://")
        val afterScheme = brokerUrl.substringAfter("://")
        // Extract path (e.g. "/mqtt" from "mqtt.monitorterop.my.id/mqtt")
        val pathAndMaybePort = afterScheme
        val path = if (pathAndMaybePort.contains("/")) "/${pathAndMaybePort.substringAfter("/")}" else ""
        val hostAndPort = pathAndMaybePort.substringBefore("/")
        // Round 29 audit P1 #10: refuse to silently downgrade to plaintext
        // when the server response carries an unknown scheme. Previously
        // `else -> "tcp://"` accepted any string (typo, hostile response,
        // misconfigured proxy) and sent the connection in cleartext. Now
        // we only allow wss:// and ssl:// for production, and tcp://
        // ONLY for the dev flavor — controlled by BuildConfig, not by
        // a server-controlled string. The brokerUrl is a runtime param
        // because the Android side fetches it from /api/config/campus,
        // so we can't trust it as much as a hardcoded value.
        val clientScheme = when (rawScheme) {
            "wss" -> "wss://"
            "ssl" -> "ssl://"
            "tcp" -> if (BuildConfig.DEBUG) "tcp://" else {
                // Production build + tcp:// in server response = something
                // is wrong (downgrade attack, misconfigured broker). Refuse.
                throw IllegalStateException(
                    "Plaintext tcp:// MQTT rejected in production build. " +
                    "Server-advertised URL: $brokerUrl"
                )
            }
            else -> throw IllegalArgumentException(
                "Unknown MQTT scheme '$rawScheme' in broker URL: $brokerUrl. " +
                "Expected one of: wss, ssl, tcp (dev only)."
            )
        }
        val clientId = "monitorung-${UUID.randomUUID().toString().take(12)}"
        // MemoryPersistence: no disk I/O, no leak across logout (key file
        // would persist past token revocation).
        val mqtt = MqttAsyncClient(
            "$clientScheme$hostAndPort$path",
            clientId,
            MemoryPersistence(),
        )
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            // Reconnect ditangani loop di start() (backoff + fallback). Auto-reconnect
            // Paho membuat klien lama terus mencoba sendiri di samping klien baru.
            isAutomaticReconnect = false
            connectionTimeout = 10
            keepAliveInterval = 30
            // Wave 4: password auth. Production broker (mosquitto) is exposed
            // publicly via Cloudflare Tunnel → no-auth would let anyone publish
            // fake data to students/$id/logs or subscribe to dashboard/broadcast.
            // Username/password baked into APK via BuildConfig (same shared
            // secret as the server-side subscriber). Trade-off: APK-extractable
            // secret — proper hardening is TLS + client certs (future wave).
            if (BuildConfig.MQTT_USERNAME.isNotEmpty()) {
                userName = BuildConfig.MQTT_USERNAME
                password = BuildConfig.MQTT_PASSWORD.toCharArray()
            }
            // Backward compat: dev flavor or local broker with allow_anonymous=true
            // leaves userName/password unset → paho sends CONNECT without auth.
        }
        mqtt.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable) {
                Log.w(TAG, "connectionLost: ${cause.message}")
                _isConnected.value = false
                lost.complete(Unit)
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                if (message == null) return
                val text = String(message.payload, Charsets.UTF_8)
                runCatching {
                    // gson.fromJson returns Map<Any?, Any?> for raw Map.class;
                    // narrow to Map<String, Any?> so downstream consumers get
                    // typed keys. Numeric keys (rare) end up stringified via
                    // toString() — acceptable for our event names which are
                    // always strings in the server schema.
                    val raw = gson.fromJson(text, Map::class.java)
                        ?.mapKeys { it.key.toString() }
                        ?: emptyMap<String, Any?>()
                    val eventName = (raw["event"] as? String) ?: "unknown"
                    scope.launch { _events.emit(MqttEvent(eventName, raw)) }
                }.onFailure {
                    // Round 30 audit (P2): don't log the raw payload —
                    // it can contain student NIMs, locations, and
                    // usage data. Log only the error class + size.
                    Log.w(TAG, "parse failed (len=${text.length}): ${it.javaClass.simpleName}", it)
                }
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
        })
        // MqttAsyncClient.connect() returns IMqttToken — wait for completion in
        // this suspend function. subscribe() also returns IMqttToken.
        // pendingClient: finally di loop tetap bisa menutup klien ini bila
        // connect/subscribe gagal sebelum fungsi ini kembali.
        pendingClient = mqtt
        mqtt.connect(opts).waitForCompletion(15_000)
        if (BuildConfig.DEBUG) Log.d(TAG, "MQTT connected: broker=$brokerUrl client_id=$clientId")
        mqtt.subscribe("dashboard/broadcast", 1).waitForCompletion(15_000)
        pendingClient = null
        client = mqtt
        _isConnected.value = true
        for ((topic, payload) in pendingByTopic.entries) {
            if (pendingByTopic.remove(topic, payload)) sendSigned(mqtt, topic, payload)
        }
        return mqtt
    }

}

data class MqttEvent(
    val name: String,
    val payload: Map<String, Any?>,
)

private const val TAG = "MqttPushClient"

internal fun mqttSignature(topic: String, payload: String, sentAt: Long, token: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    val message = "monitorung-mqtt-v1\n$topic\n$sentAt\n$payload"
    return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
