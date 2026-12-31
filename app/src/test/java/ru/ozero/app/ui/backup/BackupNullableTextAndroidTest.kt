package ru.ozero.app.ui.backup

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupNullableTextAndroidTest {
    @Test
    fun nullAndEmptyOptionalTextMatchMissingTextAcrossBackupSections() {
        fun backup(value: Any?): String {
            val slot = JSONObject(
                """{"id":"1","name":"sample","priv":"fixture","peerPub":"fixture",
                "peerEndpoint":"192.0.2.1:2408","ifaceV4":"192.0.2.2/32","ifaceV6":"2001:db8::1/128"}"""
            )
                .putOpt("awgI1Hex", value)
            val saved = JSONObject().put("id", "s").put("command", "sample").putOpt("name", value)
            val strategy = JSONObject().put("settings", JSONObject().putOpt("customStrategies", value))
                .put("savedStrategies", JSONArray().put(saved))
            val masque = JSONObject().put("transport", "AUTO").put("autoEnabled", false).putOpt("profileJson", value)
            return JSONObject().put("version", 1)
                .put("settings", JSONObject().putOpt("customDnsServers", value))
                .put("urnetwork", JSONObject().put("selectedLocation", JSONObject().putOpt("city", value)))
                .put("masque", masque)
                .put("warpSlots", JSONArray().put(slot)).put("strategy", strategy).toString()
        }

        val missing = AppBackupSerializer.deserialize(backup(null))
        assertFalse(BackupCategory.DNS_HOSTS.isPresentIn(missing))
        for (value in listOf(JSONObject.NULL, "")) {
            val restored = AppBackupSerializer.deserialize(backup(value))
            assertFalse("No DNS configuration was backed up", BackupCategory.DNS_HOSTS.isPresentIn(restored))
            assertEquals(missing, restored)
            assertEquals(missing, AppBackupSerializer.deserialize(AppBackupSerializer.serialize(restored)))
        }
    }

    @Test
    fun realDnsAndActualTextNullRemainDataAndExplicitRoutingClearIsPreserved() {
        val archive = """{"version":1,"settings":{"customDnsServers":"192.0.2.1","routingConfigJson":""},
            "strategy":{"savedStrategies":[{"id":"s","command":"sample","name":"null"}]}}"""
        val result = AppBackupSerializer.deserialize(archive)
        assertEquals("192.0.2.1", result.settings.customDnsServers)
        assertTrue(BackupCategory.DNS_HOSTS.isPresentIn(result))
        assertEquals("", result.settings.routingConfigJson)
        assertEquals("null", result.strategy?.savedStrategies?.single()?.name)
        assertEquals(result, AppBackupSerializer.deserialize(AppBackupSerializer.serialize(result)))
    }
}
