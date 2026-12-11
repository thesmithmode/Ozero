package ru.ozero.corebackup

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BackupSettingsOperaValidationTest {

    @Test
    fun `settings deserializer rejects unsupported Opera region selection and server address`() {
        val settings = BackupSettingsSerializer.deserialize(
            JSONObject()
                .put("operaRegion", "AF")
                .put("operaSelection", "least-busy")
                .put("operaServerAddress", "not-an-Opera-endpoint"),
        )

        assertNull(settings.operaRegion)
        assertNull(settings.operaSelection)
        assertNull(settings.operaServerAddress)
    }

    @Test
    fun `settings deserializer keeps supported Opera values`() {
        val settings = BackupSettingsSerializer.deserialize(
            JSONObject()
                .put("operaRegion", "EU")
                .put("operaSelection", "fastest")
                .put("operaServerAddress", "example.com,192.0.2.7:443"),
        )

        assertEquals("EU", settings.operaRegion)
        assertEquals("fastest", settings.operaSelection)
        assertEquals("example.com,192.0.2.7:443", settings.operaServerAddress)
    }
}
