package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.ByeDpiUiSettings

class DesktopBackupVersion22ByeDpiTest {
    private val password = "version-22-password".toCharArray()

    private fun roundTrip(settings: DesktopByeDpiSettings) {
        val preferences = DesktopUserPreferences(singboxSelectionId = "sb-profile")
        val data = DesktopBackupData(preferences, emptyList(), byeDpiSettings = settings)
        val archive = DesktopBackupArchive.encrypt(data, password)
        assertEquals(22, archive[4].toInt() and 0xff)
        val restored = DesktopBackupArchive.decrypt(archive, password)
        assertEquals(preferences, restored.preferences)
        assertEquals(settings, restored.byeDpiSettings)
    }

    @Test
    fun `version 22 restores default ByeDPI settings without UI or DNS fields`() {
        roundTrip(DesktopByeDpiSettings())
    }

    @Test
    fun `version 22 restores UI settings without DNS fields`() {
        roundTrip(DesktopByeDpiSettings(useUiMode = true))
    }

    @Test
    fun `version 22 restores ByeDPI DNS servers`() {
        roundTrip(DesktopByeDpiSettings(useUiMode = true, dnsServers = listOf("9.9.9.9")))
    }

    private fun document(version: Int): JSONObject = versionSixDocument().apply {
        remove("appMode")
        put("version", version)
        put("categories", JSONArray().put("CORE").put("BYEDPI"))
        put("localSingboxProfile", JSONObject.NULL)
        put("masqueTransport", "AUTO")
        put("routingPolicy", JSONObject.NULL)
        put("gfVpn", JSONObject.NULL)
        getJSONObject("preferences")
            .put("warpTransportId", "WARP")
            .put("fptnBypassMethod", "SNI")
            .put("fptnReconnectOnNetworkChange", true)
            .put("fptnReconnectOnIpChange", false)
            .put("fptnMaxReconnectAttempts", "5")
            .put("fptnReconnectPauseSeconds", "2")
            .put("fptnResetServerOnDisconnect", true)
            .apply { if (version >= 22) put("singboxSelectionId", "") }
        getJSONObject("byeDpiSettings")
            .put("savedStrategies", JSONArray())
            .put("useUiMode", true)
            .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
            .put("dnsServers", JSONArray().put("9.9.9.9"))
    }

    private fun decode(document: JSONObject, version: Int) =
        DesktopBackupArchive.decrypt(legacyArchive(document.toString(), version, password), password)

    @Test
    fun `version 22 rejects malformed DNS and incomplete neighboring UI fields`() {
        assertEquals(listOf("9.9.9.9"), decode(document(22), 22).byeDpiSettings.dnsServers)
        val invalid = listOf(
            document(22).also { it.getJSONObject("byeDpiSettings").put("dnsServers", "9.9.9.9") },
            document(22).also { it.getJSONObject("byeDpiSettings").put("dnsServers", JSONArray()) },
            document(22).also { it.getJSONObject("byeDpiSettings").put("dnsServers", JSONArray().put("bad host")) },
            document(22).also { it.getJSONObject("byeDpiSettings").remove("uiSettings") },
            document(22).also { it.getJSONObject("byeDpiSettings").remove("savedStrategies") },
            document(22).also { it.getJSONObject("preferences").remove("singboxSelectionId") },
        )
        invalid.forEach { assertThrows(IOException::class.java) { decode(it, 22) } }
    }

    @Test
    fun `version 21 still requires DNS fields`() {
        assertEquals(listOf("9.9.9.9"), decode(document(21), 21).byeDpiSettings.dnsServers)
        val missing = document(21).also { it.getJSONObject("byeDpiSettings").remove("dnsServers") }
        assertThrows(IOException::class.java) { decode(missing, 21) }
    }
}
