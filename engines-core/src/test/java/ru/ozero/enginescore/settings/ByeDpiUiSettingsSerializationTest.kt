package ru.ozero.enginescore.settings

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ByeDpiUiSettingsSerializationTest {

    @Test
    fun `serialization round trips every configurable field`() {
        val settings = ByeDpiUiSettings(
            maxConnections = 19,
            bufferSize = 8192,
            defaultTtl = 64,
            noDomain = true,
            desyncHttp = false,
            desyncHttps = true,
            desyncUdp = true,
            desyncMethod = ByeDpiUiSettings.DesyncMethod.DISOOB,
            splitPosition = 7,
            splitAtHost = true,
            fakeTtl = 9,
            fakeSni = "example.test",
            fakeOffset = 3,
            oobChar = "!",
            hostMixedCase = true,
            domainMixedCase = true,
            hostRemoveSpaces = true,
            tlsRecordSplit = true,
            tlsRecordSplitPosition = 4,
            tlsRecordSplitAtSni = true,
            tcpFastOpen = true,
            udpFakeCount = 5,
            dropSack = true,
        )

        assertEquals(settings, ByeDpiUiSettings.fromJson(settings.toJson()))
    }

    @Test
    fun `null blank and malformed json return the shared defaults`() {
        listOf(null, "", " \n\t", "{broken").forEach { raw ->
            assertEquals(ByeDpiUiSettings.DEFAULT, ByeDpiUiSettings.fromJson(raw))
        }
    }

    @Test
    fun `legacy default udp value migrates to current default`() {
        val migrated = ByeDpiUiSettings.fromJson("{\"desyncUdp\":true}")

        assertEquals(ByeDpiUiSettings.DEFAULT, migrated)
        assertEquals(false, migrated.desyncUdp)
    }

    @Test
    fun `non-default legacy values are preserved while unknown method falls back`() {
        val migrated = ByeDpiUiSettings.fromJson(
            """{"maxConnections":42,"desyncUdp":true,"desyncMethod":"future"}""",
        )

        assertEquals(42, migrated.maxConnections)
        assertEquals(true, migrated.desyncUdp)
        assertEquals(ByeDpiUiSettings.DEFAULT_DESYNC_METHOD, migrated.desyncMethod)
    }

    @Test
    fun `partial versioned json fills missing keys and normalizes oob character`() {
        val decoded = ByeDpiUiSettings.fromJson(
            """{"schemaVersion":1,"maxConnections":9,"oobChar":"xy"}""",
        )

        assertEquals(9, decoded.maxConnections)
        assertEquals("x", decoded.oobChar)
        assertEquals(ByeDpiUiSettings.DEFAULT_BUFFER_SIZE, decoded.bufferSize)
        assertEquals(ByeDpiUiSettings.DEFAULT_DESYNC_UDP, decoded.desyncUdp)
        assertNotEquals(ByeDpiUiSettings.DEFAULT, decoded)
    }

    @Test
    fun `empty oob character and invalid enum use safe defaults`() {
        val decoded = ByeDpiUiSettings.fromJson(
            """{"schemaVersion":1,"oobChar":"","desyncMethod":"INVALID"}""",
        )

        assertEquals(ByeDpiUiSettings.DEFAULT_OOB_CHAR, decoded.oobChar)
        assertEquals(ByeDpiUiSettings.DEFAULT_DESYNC_METHOD, decoded.desyncMethod)
        assertEquals(1, JSONObject(decoded.toJson()).getInt("schemaVersion"))
    }
}
