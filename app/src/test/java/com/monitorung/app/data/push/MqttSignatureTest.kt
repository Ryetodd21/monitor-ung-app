package com.monitorung.app.data.push

import com.monitorung.app.domain.repository.AuthRepository
import com.monitorung.app.domain.repository.CampusConfigRepository
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MqttSignatureTest {
    @Test
    fun signatureMatchesBackendAndBindsTopicPayloadAndTime() {
        val topic = "students/student-one/logs"
        val payload = "{\"total_screen_time_minutes\":10}"
        val token = "test-session-secret"
        val signature = mqttSignature(topic, payload, 1700000000L, token)
        assertEquals("946031d167e9a0c1a91817ca33f037c786dcf1632671570c853b8f29163bfbf6", signature)
        assertNotEquals(signature, mqttSignature("students/student-two/logs", payload, 1700000000L, token))
        assertNotEquals(signature, mqttSignature(topic, "{}", 1700000000L, token))
        assertNotEquals(signature, mqttSignature(topic, payload, 1700000001L, token))
        assertNotEquals(signature, mqttSignature(topic, payload, 1700000000L, "another-session"))
    }

    @Test
    fun queuesLatestPayloadPerTopicWhileConnectingAndClearsOnStop() {
        val config = Proxy.newProxyInstance(
            CampusConfigRepository::class.java.classLoader,
            arrayOf(CampusConfigRepository::class.java),
        ) { _, m, _ -> if (m.name.startsWith("getMqtt")) "" else Unit } as CampusConfigRepository
        val auth = Proxy.newProxyInstance(
            AuthRepository::class.java.classLoader,
            arrayOf(AuthRepository::class.java),
        ) { _, _, _ -> null } as AuthRepository
        val client = MqttPushClient(config, auth)

        client.publish("students/s1/logs", "ignored-when-stopped")
        assertEquals(0, client.pendingByTopic.size)

        client.start()
        client.publish("students/s1/logs", "{\"v\":1}")
        client.publish("students/s1/logs", "{\"v\":2}")
        assertEquals("{\"v\":2}", client.pendingByTopic["students/s1/logs"])

        client.stop()
        assertEquals(0, client.pendingByTopic.size)
    }
}
