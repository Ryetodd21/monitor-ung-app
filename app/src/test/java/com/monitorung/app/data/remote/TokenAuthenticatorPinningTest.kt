package com.monitorung.app.data.remote

import com.monitorung.app.di.NetworkModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenAuthenticatorPinningTest {

    @Test
    fun `shared certificate pinner enforces primary and backup pins for prod host`() {
        val pinner = NetworkModule.buildCertificatePinner()
        val pins = pinner.pins.filter { it.pattern == "monitorterop.my.id" }

        assertEquals(2, pins.size)
        assertTrue(pins.all { it.hashAlgorithm == "sha256" })
    }
}
