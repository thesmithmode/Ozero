package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner

class InstalledWindowsDirectSmokeTest {
    @Test
    fun `startup diagnostics never include paths endpoints or exception text`() {
        fun category(failure: Exception) = InstalledWindowsDirectSmoke.failureCategory(
            SingboxPolicyTunRunner.State.Failed("private profile", failure),
        )
        assertEquals("classifier-prepare", category(IllegalStateException("Classifier service preparation failed")))
        assertEquals("classifier-rpc", category(IllegalStateException("Classifier service request failed")))
        assertEquals("broker-busy", category(IllegalStateException("Windows broker is already in use")))
        assertEquals("configuration", category(IllegalArgumentException("private config")))
        assertEquals("io", category(java.io.IOException("endpoint")))
        assertEquals("startup", category(IllegalStateException("private profile")))
        assertEquals("startup", InstalledWindowsDirectSmoke.failureCategory(null))
    }

    @Test
    fun `DNS probe requires matching question a complete nontruncated response and an answer`() {
        val query = byteArrayOf(0x4f, 0x5a, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 97, 0, 0, 1, 0, 1)
        val response = query.copyOf(query.size + 16).apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte()
            this[7] = 1
        }
        assertTrue(InstalledWindowsDirectSmoke.validDnsResponse(query, response, response.size))
        for (index in listOf(0, 2, 3, 5, 7, 13)) {
            val invalid = response.copyOf()
            invalid[index] = when (index) {
                2 -> 0x83.toByte()
                3 -> 0x83.toByte()
                else -> (invalid[index].toInt() xor 1).toByte()
            }
            assertFalse(InstalledWindowsDirectSmoke.validDnsResponse(query, invalid, invalid.size))
        }
        assertFalse(InstalledWindowsDirectSmoke.validDnsResponse(query, response, query.size))
    }
}
