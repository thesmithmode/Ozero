package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingPresets

internal class DesktopPrivateArchiveAdmissionTest {
    private val password = "disposable backup test only".toCharArray()
    private val gf = GfVpnV2Settings(
        manualLinks = "fixture",
        subscriptionUrls = listOf("https://example.invalid/sub"),
        cachedLinks = listOf(GfVpnCachedLink("fixture", "source", "DE")),
    )
    private val routes = RoutingPresets.fullTunnel().copy(privateDirect = false)

    private fun document(version: Int = 13): JSONObject = versionSixDocument().apply {
        remove("appMode")
        put("version", version)
        put("categories", JSONArray(listOf("CORE", "MASQUE", "GFVPN")))
        put("localSingboxProfile", JSONObject.NULL)
        put("routingPolicy", JSONObject(DesktopRoutingConfigJson.toJson(routes)))
        put("masqueTransport", "AUTO")
        put("gfVpn", DesktopGfVpnSettingsStore.encode(gf))
    }

    private fun decrypt(doc: JSONObject, version: Int = 13): DesktopBackupData =
        DesktopBackupArchive.decrypt(legacyArchive(doc.toString(), version, password), password)

    @ParameterizedTest
    @ValueSource(strings = ["H2", "H3"])
    fun `explicit MASQUE transport without account survives v3 routing and gfVPN backup`(transport: String) {
        val data = DesktopBackupData(
            DesktopUserPreferences(),
            emptyList(),
            masqueTransport = transport,
            categories = setOf(BackupCategory.CORE, BackupCategory.MASQUE, BackupCategory.GFVPN),
            routingConfig = routes,
            gfVpnSettings = gf,
        )
        val restored = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(data, password), password)
        assertNull(restored.masqueProfileJson)
        assertEquals(MasqueTransport.valueOf(transport).name, restored.masqueTransport)
        assertEquals(routes, restored.routingConfig)
        assertEquals(gf, restored.gfVpnSettings)
    }

    @Test
    fun `legacy archive format cannot smuggle a new private category`() {
        val doc = document(12).apply { remove("gfVpn") }
        val failure = assertThrows(IOException::class.java) { decrypt(doc, 12) }
        assertEquals("Backup categories are invalid", failure.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "missing-gf-category", "invalid-gf-section", "routing-without-core", "invalid-routing-section",
            "invalid-masque-transport", "transport-without-masque-category", "unknown-masque-transport"
        ],
    )
    fun `authenticated archive rejects inconsistent category and section metadata`(case: String) {
        val doc = document()
        val expected = when (case) {
            "missing-gf-category" -> {
                doc.put("categories", JSONArray(listOf("CORE", "MASQUE")))
                "Missing gfVPN category"
            }
            "invalid-gf-section" -> {
                doc.put("gfVpn", 42)
                "Invalid gfVPN archive section"
            }
            "routing-without-core" -> {
                doc.put("categories", JSONArray(listOf("GFVPN", "MASQUE")))
                "Routing must belong to core settings"
            }
            "invalid-routing-section" -> {
                doc.put("routingPolicy", JSONArray())
                "Backup routing policy is invalid"
            }
            "invalid-masque-transport" -> {
                doc.put("masqueTransport", 42)
                "Backup MASQUE transport is invalid"
            }
            "transport-without-masque-category" -> {
                doc.put("categories", JSONArray(listOf("CORE", "GFVPN")))
                doc.put("masqueTransport", "H2")
                "Backup standalone MASQUE transport is invalid"
            }
            else -> {
                doc.put("masqueTransport", "unknown")
                "Backup standalone MASQUE transport is invalid"
            }
        }
        val failure = assertThrows(IOException::class.java) { decrypt(doc) }
        assertEquals(expected, failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["urls-type", "link-type", "cached-type", "country-type", "negative-clock", "wrong-version"])
    fun `gfVPN import refuses a malformed section instead of silently dropping a source`(case: String) {
        val doc = document()
        val section = doc.getJSONObject("gfVpn")
        val cache = section.getJSONArray("cachedLinks")
        when (case) {
            "urls-type" -> section.put("subscriptionUrls", "https://example.invalid")
            "link-type" -> cache.getJSONObject(0).put("link", 123)
            "cached-type" -> cache.put(0, "unexpected")
            "country-type" -> cache.getJSONObject(0).put("country", 123)
            "negative-clock" -> section.put("lastRefreshMs", -1)
            else -> section.put("version", 2)
        }
        val failure = assertThrows(IOException::class.java) { decrypt(doc) }
        assertEquals("Некорректная секция gfVPN в резервной копии", failure.message)
    }
}
