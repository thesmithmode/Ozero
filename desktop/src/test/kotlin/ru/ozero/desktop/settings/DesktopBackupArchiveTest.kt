package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.UnsupportedDesktopWarpPeerException
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.shared.routingui.RoutingConfig

@Suppress("LargeClass")
class DesktopBackupArchiveTest {
    @Test
    fun `archive preserves separate singbox selection and group policy`() {
        val preferences = DesktopUserPreferences(
            lastEngineId = "WARP", selectedServerId = "warp-slot",
            singboxSelectionId = "sb-profile", singboxAutoSelect = true, singboxAutoGroupId = "group-1",
            singboxExcludedCountriesByGroup = mapOf("group-1" to setOf("DE")), singboxPinnedProfileId = "profile",
        )
        val password = "test-password".toCharArray()
        val archive = DesktopBackupArchive.encrypt(DesktopBackupData(preferences, emptyList()), password)
        val restored = DesktopBackupArchive.decrypt(archive, password).preferences
        assertEquals(preferences, restored)
    }

    @TempDir
    lateinit var directory: Path

    @Test
    fun `archive version is the highest required by selected features`() {
        val password = "file-test-password".toCharArray()
        val base = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val partial = base.copy(categories = setOf(BackupCategory.CORE))
        val combined = base.copy(
            preferences = DesktopUserPreferences(singboxAutoSelect = true),
            routingConfig = RoutingConfig(),
            byeDpiSettings = DesktopByeDpiSettings(useUiMode = true),
        )
        val customDns = combined.copy(
            byeDpiSettings = combined.byeDpiSettings.copy(dnsServers = listOf("9.9.9.9", "149.112.112.112")),
        )
        val cases = listOf(
            9 to base,
            10 to partial,
            11 to base.copy(masqueTransport = "H2"),
            12 to base.copy(routingConfig = RoutingConfig()),
            13 to base.copy(categories = BackupCategory.standard + BackupCategory.GFVPN),
            14 to base.copy(preferences = DesktopUserPreferences(singboxAutoSelect = true)),
            17 to base.copy(byeDpiSettings = DesktopByeDpiSettings(useUiMode = true)),
            17 to combined,
            18 to base.copy(preferences = DesktopUserPreferences(warpTransportId = "MASQUE")),
            18 to combined.copy(preferences = combined.preferences.copy(warpTransportId = "MASQUE")),
            19 to base.copy(
                preferences = DesktopUserPreferences(
                    urNetworkProvideNetwork = ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork.ALL,
                ),
            ),
            10 to combined.copy(categories = setOf(BackupCategory.MASQUE)),
            21 to customDns,
            10 to customDns.copy(categories = setOf(BackupCategory.MASQUE)),
        )
        cases.forEach { (expected, data) ->
            val archive = DesktopBackupArchive.encrypt(data, password)
            assertEquals(expected, archive[4].toInt() and 0xff)
            val restored = DesktopBackupArchive.decrypt(archive, password)
            assertEquals(data.categories, restored.categories)
            assertEquals(data.selectedData().byeDpiSettings, restored.byeDpiSettings)
            assertEquals(
                data.selectedData().preferences.urNetworkProvideNetwork,
                restored.preferences.urNetworkProvideNetwork,
            )
        }
    }

    @Test
    fun `historical version remains readable and next unknown version is rejected`() {
        val password = "file-test-password".toCharArray()
        val historical = versionSixDocument()
        val missingDns = JSONObject(historical.toString()).put("version", 21)
        val unsupported = JSONObject(historical.toString()).put("version", 23)
        val cases = listOf(6 to historical, 21 to missingDns, 23 to unsupported)
        cases.forEach { (version, document) ->
            val archive = legacyArchive(document.toString(), version, password)
            if (version == 6) {
                assertEquals(BackupCategory.standard, DesktopBackupArchive.decrypt(archive, password).categories)
            } else {
                assertThrows(java.io.IOException::class.java) { DesktopBackupArchive.decrypt(archive, password) }
            }
        }
    }

    @Test
    fun `FPTN settings round trip and legacy archives use defaults`() {
        val password = "file-test-password".toCharArray()
        for (limit in listOf(1, 10)) {
            for (method in FptnBypassMethod.entries) {
                val preferences = DesktopUserPreferences(
                    fptnBypassMethod = method,
                    fptnReconnectOnNetworkChange = false,
                    fptnReconnectOnIpChange = true,
                    fptnMaxReconnectAttempts = limit,
                    fptnReconnectPauseSeconds = limit,
                    fptnResetServerOnDisconnect = false,
                )
                val archive = DesktopBackupArchive.encrypt(DesktopBackupData(preferences, emptyList()), password)
                assertEquals(20, archive[4].toInt())
                assertEquals(preferences, DesktopBackupArchive.decrypt(archive, password).preferences)
            }
        }
        val legacy = legacyArchive(versionSixDocument().toString(), 6, password)
        val restored = DesktopBackupArchive.decrypt(legacy, password).preferences
        assertEquals(DesktopUserPreferences(), restored)
        val excluded = DesktopBackupData(
            DesktopUserPreferences(fptnReconnectOnIpChange = true), emptyList(),
            categories = setOf(BackupCategory.MASQUE),
        )
        val archive = DesktopBackupArchive.encrypt(excluded, password)
        assertEquals(10, archive[4].toInt())
        assertEquals(DesktopUserPreferences(), DesktopBackupArchive.decrypt(archive, password).preferences)
    }

    @Test
    fun `version twenty rejects missing wrong typed and out of range FPTN fields`() {
        val password = "file-test-password".toCharArray()
        fun document(): JSONObject = versionSixDocument().apply {
            remove("appMode")
            put("version", 20)
            put("categories", JSONArray().put("CORE"))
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
        }
        fun decode(doc: JSONObject, version: Int = 20) =
            DesktopBackupArchive.decrypt(legacyArchive(doc.toString(), version, password), password)
        assertEquals(DesktopUserPreferences(), decode(document()).preferences)
        val invalid = listOf(
            document().also { it.getJSONObject("preferences").remove("fptnBypassMethod") },
            document().also { it.getJSONObject("preferences").put("fptnBypassMethod", "unknown") },
            document().also { it.getJSONObject("preferences").put("fptnReconnectOnIpChange", "true") },
            document().also { it.getJSONObject("preferences").put("fptnMaxReconnectAttempts", "0") },
            document().also { it.getJSONObject("preferences").put("fptnMaxReconnectAttempts", "11") },
            document().also { it.getJSONObject("preferences").put("fptnReconnectPauseSeconds", "0") },
            document().also { it.getJSONObject("preferences").put("fptnReconnectPauseSeconds", "11") },
            document().also { it.getJSONObject("preferences").put("fptnReconnectPauseSeconds", 2) },
            document().put("categories", JSONArray().put("MASQUE")),
        )
        invalid.forEach { assertThrows(java.io.IOException::class.java) { decode(it) } }
        val oldWithNewField = document().put("version", 19)
        assertThrows(java.io.IOException::class.java) { decode(oldWithNewField, 19) }
        val preferences = oldWithNewField.getJSONObject("preferences")
        listOf(
            "fptnBypassMethod", "fptnReconnectOnNetworkChange", "fptnReconnectOnIpChange",
            "fptnMaxReconnectAttempts", "fptnReconnectPauseSeconds", "fptnResetServerOnDisconnect",
        )
            .forEach(preferences::remove)
        assertEquals(DesktopUserPreferences(), decode(oldWithNewField, 19).preferences)
    }

    @Test
    fun `WARP transport choice survives backup without changing manual selection`() {
        val password = "file-test-password".toCharArray()
        val choices = listOf(
            null to "MASQUE",
            "WARP" to "MASQUE",
            "MASQUE" to "WARP",
            "MASQUE" to "MASQUE",
            "WARP" to "WARP",
        )
        choices.forEach { (manual, transport) ->
            val preferences = DesktopUserPreferences(manualEngineId = manual, warpTransportId = transport)
            val source = DesktopBackupData(preferences, emptyList(), categories = setOf(BackupCategory.CORE))
            val archive = DesktopBackupArchive.encrypt(source, password)
            val legacyChoice = if (manual == "MASQUE") "MASQUE" else "WARP"
            assertEquals(if (transport == legacyChoice) 10 else 18, archive[4].toInt())
            assertEquals(preferences, DesktopBackupArchive.decrypt(archive, password).preferences)
        }
        val excluded = DesktopBackupData(
            DesktopUserPreferences(warpTransportId = "MASQUE"),
            emptyList(),
            categories = setOf(BackupCategory.MASQUE),
        )
        val archive = DesktopBackupArchive.encrypt(excluded, password)
        assertEquals(10, archive[4].toInt())
        assertEquals("WARP", DesktopBackupArchive.decrypt(archive, password).preferences.warpTransportId)
    }

    @Test
    fun `version eighteen requires a valid core WARP transport and complete schema`() {
        val password = "file-test-password".toCharArray()
        fun document(): JSONObject = versionSixDocument().apply {
            remove("appMode")
            put("version", 18)
            put("categories", JSONArray().put("CORE"))
            put("localSingboxProfile", JSONObject.NULL)
            put("masqueTransport", "AUTO")
            put("routingPolicy", JSONObject.NULL)
            put("gfVpn", JSONObject.NULL)
            getJSONObject("preferences").put("warpTransportId", "MASQUE")
        }
        fun decode(document: JSONObject, version: Int = 18) =
            DesktopBackupArchive.decrypt(legacyArchive(document.toString(), version, password), password)

        assertEquals("MASQUE", decode(document()).preferences.warpTransportId)
        val warpDocument = document().also { it.getJSONObject("preferences").put("warpTransportId", "WARP") }
        assertEquals("WARP", decode(warpDocument).preferences.warpTransportId)
        val invalid = listOf(
            document().also { it.getJSONObject("preferences").remove("warpTransportId") },
            document().also { it.getJSONObject("preferences").put("warpTransportId", "invalid") },
            document().also { it.getJSONObject("preferences").put("warpTransportId", 1) },
            document().also { it.getJSONObject("preferences").put("warpTransportId", JSONObject.NULL) },
            document().put("categories", JSONArray().put("MASQUE")),
            document().also { it.remove("gfVpn") },
            document().put("futureSection", true),
        )
        invalid.forEach { payload ->
            assertThrows(java.io.IOException::class.java) { decode(payload) }
        }
        val old = document().put("version", 16)
        assertThrows(java.io.IOException::class.java) { decode(old, 16) }
        old.getJSONObject("preferences").remove("warpTransportId")
        assertEquals("WARP", decode(old, 16).preferences.warpTransportId)
        val historical = versionSixDocument().apply { getJSONObject("preferences").put("manualEngineId", "MASQUE") }
        assertEquals("MASQUE", decode(historical, 6).preferences.warpTransportId)
    }

    @Test
    fun `UI and command settings survive an encrypted backup in either selected mode`() {
        val password = "file-test-password".toCharArray()
        val ui = ByeDpiUiSettings.DEFAULT.copy(maxConnections = 256)
        for (selected in listOf(true, false)) {
            val settings = DesktopByeDpiSettings(args = "-s7 -An", useUiMode = selected, uiSettings = ui)
            val source = DesktopBackupData(DesktopUserPreferences(), emptyList(), byeDpiSettings = settings)
            val archive = DesktopBackupArchive.encrypt(source, password)
            assertEquals(17, archive[4].toInt())
            val restored = DesktopBackupArchive.decrypt(archive, password).byeDpiSettings
            assertEquals(settings, restored)
            assertEquals("-s7 -An", restored.copy(useUiMode = false).effectiveArgs())
            assertEquals(
                settings.copy(useUiMode = true).effectiveArgs(),
                restored.copy(useUiMode = true).effectiveArgs(),
            )
        }
    }

    @Test
    fun `version seventeen requires complete typed UI state and saved library`() {
        val password = "file-test-password".toCharArray()
        fun document(): JSONObject = versionSixDocument().apply {
            remove("appMode")
            put("version", 17)
            put("categories", JSONArray().put("BYEDPI"))
            put("localSingboxProfile", JSONObject.NULL)
            put("masqueTransport", "AUTO")
            put("routingPolicy", JSONObject.NULL)
            put("gfVpn", JSONObject.NULL)
            getJSONObject("byeDpiSettings")
                .put("savedStrategies", JSONArray())
                .put("useUiMode", true)
                .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
        }
        val valid = document()
        assertTrue(
            DesktopBackupArchive.decrypt(legacyArchive(valid.toString(), 17, password), password)
                .byeDpiSettings.useUiMode,
        )
        val missingLibrary = document().also { it.getJSONObject("byeDpiSettings").remove("savedStrategies") }
        val invalidMode = document().also { it.getJSONObject("byeDpiSettings").put("useUiMode", "true") }
        val futureField = document().also {
            it.getJSONObject("byeDpiSettings").getJSONObject("uiSettings").put("future", true)
        }
        listOf(missingLibrary, invalidMode, futureField).forEach { payload ->
            assertThrows(java.io.IOException::class.java) {
                DesktopBackupArchive.decrypt(legacyArchive(payload.toString(), 17, password), password)
            }
        }
    }

    @Test
    fun `standalone transport requires a MASQUE category and an explicit supported mode`() {
        val password = "correct horse battery staple".toCharArray()
        fun document(): JSONObject = versionSixDocument().apply {
            remove("appMode")
            put("version", 11)
            put("categories", JSONArray().put("MASQUE"))
            put("localSingboxProfile", JSONObject.NULL)
            put("masqueTransport", "H2")
        }

        val valid = document()
        val restored = DesktopBackupArchive.decrypt(legacyArchive(valid.toString(), 11, password), password)
        assertEquals("H2", restored.masqueTransport)
        val invalid = listOf(
            document().put("masqueTransport", "AUTO"),
            document().put("masqueTransport", 7),
            document().put("categories", JSONArray().put("CORE")),
        )
        invalid.forEach { payload ->
            assertThrows(java.io.IOException::class.java) {
                DesktopBackupArchive.decrypt(legacyArchive(payload.toString(), 11, password), password)
            }
        }
    }

    @Test
    fun `archive schema rejects missing and unknown sections and unsupported versions`() {
        val password = "correct horse battery staple".toCharArray()
        fun document(): JSONObject = versionSixDocument().apply {
            remove("appMode")
            put("version", 11)
            put("categories", JSONArray().put("MASQUE"))
            put("localSingboxProfile", JSONObject.NULL)
            put("masqueTransport", "H2")
        }
        val missing = document().apply { remove("localSingboxProfile") }
        val extra = document().put("futureSection", JSONObject())
        for (payload in listOf(missing, extra)) {
            assertThrows(java.io.IOException::class.java) {
                DesktopBackupArchive.decrypt(legacyArchive(payload.toString(), 11, password), password)
            }
        }
        val future = document().put("version", 255)
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(future.toString(), 255, password), password)
        }
    }

    @Test
    fun `numeric strings cannot masquerade as archive versions`() {
        val password = "correct horse battery staple".toCharArray()
        val payload = versionSixDocument().put("version", "6")
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(payload.toString(), 6, password), password)
        }
    }

    @Test
    fun `transport without a registered profile survives full and selected backup`() {
        val password = "file-test-password".toCharArray()
        for ((mode, categories) in listOf(
            "H2" to BackupCategory.standard,
            "H3" to setOf(BackupCategory.MASQUE),
        )) {
            val data = DesktopBackupData(
                DesktopUserPreferences(),
                emptyList(),
                masqueTransport = mode,
                categories = categories,
            )
            val bytes = DesktopBackupArchive.encrypt(data, password)
            assertEquals(11, bytes[4].toInt())
            val restored = DesktopBackupArchive.decrypt(bytes, password)
            assertNull(restored.masqueProfileJson)
            assertEquals(mode, restored.masqueTransport)
            assertEquals(categories, restored.categories)
        }
        val excluded = DesktopBackupData(
            DesktopUserPreferences(), emptyList(), masqueTransport = "H2", categories = setOf(BackupCategory.CORE),
        )
        val bytes = DesktopBackupArchive.encrypt(excluded, password)
        assertEquals(10, bytes[4].toInt())
        assertEquals("AUTO", DesktopBackupArchive.decrypt(bytes, password).masqueTransport)
    }

    @Test
    fun `selected backup categories remove unrelated credentials and retain their own settings`() {
        val source = DesktopBackupData(
            preferences = DesktopUserPreferences(languageTag = "ru-RU"),
            warpProfiles = listOf(warpSlot()),
            singboxProfileJson = "singbox-secret",
            masqueProfileJson = "masque-secret",
            masqueTransport = "H3",
            fptnToken = "fptn-secret",
            subscriptionGroups = listOf(subscriptionGroup()),
            byeDpiSettings = DesktopByeDpiSettings(hosts = listOf("private.example")),
        )

        val core = source.copy(categories = setOf(BackupCategory.CORE)).selectedData()
        assertEquals(source.preferences, core.preferences)
        assertEquals(source.warpProfiles, core.warpProfiles)
        assertEquals(source.singboxProfileJson, core.singboxProfileJson)
        assertEquals(source.fptnToken, core.fptnToken)
        assertEquals(source.subscriptionGroups, core.subscriptionGroups)
        assertNull(core.masqueProfileJson)
        assertEquals("AUTO", core.masqueTransport)
        assertEquals(DesktopByeDpiSettings(), core.byeDpiSettings)

        val masque = source.copy(categories = setOf(BackupCategory.MASQUE)).selectedData()
        assertEquals(source.masqueProfileJson, masque.masqueProfileJson)
        assertEquals("H3", masque.masqueTransport)
        assertEquals(DesktopUserPreferences(), masque.preferences)
        assertTrue(masque.warpProfiles.isEmpty())
        assertTrue(masque.subscriptionGroups.isEmpty())
        assertNull(masque.singboxProfileJson)
        assertNull(masque.fptnToken)

        val masqueAndDpi = source.copy(categories = setOf(BackupCategory.MASQUE, BackupCategory.BYEDPI)).selectedData()
        assertEquals(source.byeDpiSettings, masqueAndDpi.byeDpiSettings)
        assertEquals(source.masqueProfileJson, masqueAndDpi.masqueProfileJson)
        assertEquals("H3", masqueAndDpi.masqueTransport)
        assertEquals(source, source.selectedData())
        assertThrows(IllegalArgumentException::class.java) { source.copy(categories = emptySet()).selectedData() }
        listOf("singbox-secret", "masque-secret", "fptn-secret", "dns-secret").forEach {
            assertFalse(source.toString().contains(it))
        }
    }

    @Test
    fun `partial archive validates only selected categories and preserves their values`() {
        val source = DesktopBackupData(
            preferences = DesktopUserPreferences(languageTag = "ru-RU"),
            warpProfiles = emptyList(),
            singboxProfileJson = "invalid unselected profile",
            masqueProfileJson = "invalid unselected profile",
            fptnToken = "invalid unselected token",
            byeDpiSettings = DesktopByeDpiSettings(
                args = "-Kt,h -s2+h -An",
                hostsMode = DesktopByeDpiHostsMode.BLACKLIST,
                hosts = listOf("private.example"),
            ),
            categories = setOf(BackupCategory.BYEDPI),
        )
        val password = "correct horse battery staple".toCharArray()
        val archive = DesktopBackupArchive.encrypt(source, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertEquals(10, archive[4].toInt() and 0xff)
        assertEquals(source.selectedData(), restored)
        assertNull(restored.singboxProfileJson)
        assertNull(restored.masqueProfileJson)
        assertNull(restored.fptnToken)
    }

    @Test
    fun `archive exports migrated subscriptions and restores them to the current config path`() {
        val legacy = directory.resolve(".config/ozero-vpn/desktop-subscriptions.json")
        val group = subscriptionGroup()
        DesktopSubscriptionStore(legacy).save(listOf(group))
        val source = DesktopPaths("Linux", directory, emptyMap())
        val archive = directory.resolve("subscriptions.ozbk")
        val password = "correct horse battery staple".toCharArray()
        val data = DesktopBackupData(
            preferences = DesktopUserPreferences(),
            warpProfiles = emptyList(),
            subscriptionGroups = DesktopSubscriptionStore(source.subscriptions()).load(),
        )
        val destination = DesktopPaths("Linux", directory.resolve("other"), emptyMap())

        DesktopBackupArchive.write(archive, data, password)
        val restored = DesktopBackupArchive.read(archive, password)
        DesktopSubscriptionStore(destination.subscriptions()).save(restored.subscriptionGroups)

        assertEquals(listOf(group), DesktopSubscriptionStore(destination.subscriptions()).load())
        assertEquals(listOf(group), DesktopSubscriptionStore(legacy).load())
    }

    @Test
    fun `encrypted backup round trips profiles without exposing credentials`() {
        val password = "correct horse battery staple".toCharArray()
        val subscription = subscriptionGroup()
        val selectedSubscriptionProfile = subscription.profiles.single()
        val data = DesktopBackupData(
            preferences = DesktopUserPreferences(
                languageTag = "ru-RU",
                lastEngineId = "singbox",
                selectedServerId = "sb-${selectedSubscriptionProfile.id}",
                autoConnect = true,
                splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN,
                ipv6Enabled = true,
                dnsPresetId = "yandex",
                fptnSniDomain = "sni.example.org",
                desktopProxyChainEnabled = true,
                singboxChainProfileIds = listOf("wrapper-profile-1", "wrapper-profile-2"),
                manualEngineId = DesktopEngineOption.OPERA.name,
                engineAutoPriority = listOf(DesktopEngineOption.MASQUE.name, DesktopEngineOption.WARP.name),
                operaRegion = "AS",
                operaSelection = "RANDOM",
                operaServerAddress = "vpn.example,198.51.100.8:443",
                colorMode = DesktopColorMode.LIGHT,
            ),
            warpProfiles = listOf(warpSlot()),
            singboxProfileJson = selectedSubscriptionProfile.profileJson,
            masqueProfileJson = MASQUE_PROFILE_JSON,
            masqueTransport = "H3",
            fptnToken = FPTN_TOKEN,
            subscriptionGroups = listOf(subscription),
            byeDpiSettings = DesktopByeDpiSettings(
                args = "-Kt,h -s2+h -An",
                hostsMode = DesktopByeDpiHostsMode.BLACKLIST,
                hosts = listOf("private.example", "internal.example"),
            ),
        )

        val archive = DesktopBackupArchive.encrypt(data, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertTrue(archive.isNotEmpty())
        assertEquals(22, archive[4].toInt() and 0xff)
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(PRIVATE_KEY))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(SINGBOX_UUID))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masque-secret-token"))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(FPTN_USERNAME))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(FPTN_PASSWORD))
        assertFalse(data.toString().contains(FPTN_TOKEN))
        assertFalse(data.toString().contains(FPTN_PASSWORD))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masterdns-encryption-secret"))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("subscription-url-secret"))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("subscription-profile-secret"))
        assertFalse(data.toString().contains("subscription-url-secret"))
        assertFalse(data.toString().contains("subscription-profile-secret"))
        assertFalse(data.toString().contains("private.example"))
        assertFalse(data.toString().contains("-Kt,h"))
        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        assertEquals(data.warpProfiles.single().name, restored.warpProfiles.single().name)
        assertEquals(data.singboxProfileJson, restored.singboxProfileJson)
        assertEquals(data.masqueProfileJson, restored.masqueProfileJson)
        assertEquals(data.masqueTransport, restored.masqueTransport)
        assertEquals(data.fptnToken, restored.fptnToken)
        assertEquals(data.subscriptionGroups, restored.subscriptionGroups)
        assertEquals(data.byeDpiSettings, restored.byeDpiSettings)
        assertEquals(
            data.warpProfiles.single().profile.runtimeConfig(),
            restored.warpProfiles.single().profile.runtimeConfig(),
        )
    }

    @Test
    fun `decrypt rejects wrong password and modified archive`() {
        val archive = DesktopBackupArchive.encrypt(
            DesktopBackupData(DesktopUserPreferences(), listOf(warpSlot())),
            "correct horse battery staple".toCharArray(),
        )

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(archive, "different password value".toCharArray())
        }
        val modified = archive.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(modified, "correct horse battery staple".toCharArray())
        }
    }

    @Test
    fun `decrypt rejects unsupported outer version and authenticated corrupt plaintext`() {
        val password = "correct horse battery staple".toCharArray()
        val validArchive = DesktopBackupArchive.encrypt(
            DesktopBackupData(DesktopUserPreferences(), emptyList()),
            password,
        )
        val unsupportedVersion = validArchive.copyOf().also { it[4] = 99 }

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(unsupportedVersion, password)
        }

        val corruptPlaintext = legacyArchive("{malformed-json", 6, password)
        val malformed = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(corruptPlaintext, password)
        }
        assertEquals("Backup data is invalid", malformed.message)
    }

    @Test
    fun `decrypt rejects outer and inner version mismatch`() {
        val password = "correct horse battery staple".toCharArray()
        val mismatched = legacyArchive(versionSixDocument().toString(), 5, password)

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(mismatched, password)
        }
    }

    @Test
    fun `decrypt rejects traversal names and unsupported archive or profile fields`() {
        val password = "correct horse battery staple".toCharArray()
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), listOf(warpSlot("../outside"))),
                password,
            )
        }
        val traversal = versionSixDocument(
            JSONArray().put(warpEntry(name = "../outside")),
        )
        val unsupportedRoot = versionSixDocument().put("archivePath", "../../outside")
        val unsupportedProfile = versionSixDocument(
            JSONArray().put(warpEntry().put("archivePath", "../../outside")),
        )

        listOf(traversal, unsupportedRoot, unsupportedProfile).forEach { document ->
            assertThrows(java.io.IOException::class.java) {
                DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
            }
        }
    }

    @Test
    fun `archive rejects unsupported WARP peer before returning a restore payload`() {
        val password = "correct horse battery staple".toCharArray()
        val entry = warpEntry(config = WARP_CONFIG + "\nPresharedKey = secret-value")
        val document = versionSixDocument(JSONArray().put(entry))
        val archive = legacyArchive(document.toString(), 6, password)
        assertThrows(UnsupportedDesktopWarpPeerException::class.java) {
            DesktopBackupArchive.decrypt(archive, password)
        }
    }

    @Test
    fun `read rejects an archive larger than the supported file limit`() {
        val file = directory.resolve("oversized.ozbk")
        Files.write(file, ByteArray(MAX_ARCHIVE_BYTES + 1))

        val failure = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.read(file, "correct horse battery staple".toCharArray())
        }

        assertEquals("Backup archive exceeds the size limit", failure.message)
    }

    @Test
    fun `decrypt rejects oversized WARP profile entries`() {
        val password = "correct horse battery staple".toCharArray()
        val document = versionSixDocument(
            JSONArray().put(warpEntry(config = "x".repeat(MAX_PROFILE_BYTES + 1))),
        )

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
        }
    }

    @Test
    fun `failed archive write preserves the previous archive bytes`() {
        val target = directory.resolve("backup.ozbk")
        val password = "correct horse battery staple".toCharArray()
        val original = DesktopBackupArchive.encrypt(
            DesktopBackupData(DesktopUserPreferences(), emptyList()),
            password,
        )
        Files.write(target, original)

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.write(
                target,
                DesktopBackupData(DesktopUserPreferences(), emptyList(), fptnToken = "fptn:invalid"),
                password,
            )
        }

        assertArrayEquals(original, Files.readAllBytes(target))

        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.write(
                target,
                DesktopBackupData(DesktopUserPreferences(), listOf(warpSlot("../outside"))),
                password,
            )
        }

        assertArrayEquals(original, Files.readAllBytes(target))
    }

    @Test
    fun `backup read and write reject symbolic links without changing their target`() {
        val target = directory.resolve("private-data.bin")
        val link = directory.resolve("backup.ozbk")
        val original = "preserve existing target".toByteArray()
        val password = "correct horse battery staple".toCharArray()
        Files.write(target, original)
        try {
            Files.createSymbolicLink(link, target.fileName)
        } catch (_: UnsupportedOperationException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links are unavailable on this runner")
        } catch (failure: java.nio.file.FileSystemException) {
            val reason = failure.reason.orEmpty().lowercase()
            if (reason.contains("not supported") ||
                reason.contains("operation not permitted") ||
                reason.contains("permission denied")
            ) {
                org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links are unavailable: $failure")
            } else {
                throw failure
            }
        }

        val readFailure = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.read(link, password)
        }
        assertEquals("Backup file is not a regular file", readFailure.message)
        val writeFailure = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.write(
                link,
                DesktopBackupData(DesktopUserPreferences(), emptyList()),
                password,
            )
        }
        assertEquals("Backup destination is not a regular file", writeFailure.message)

        assertTrue(Files.isSymbolicLink(link))
        assertArrayEquals(original, Files.readAllBytes(target))
    }

    @Test
    fun `encrypt rejects short passwords`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList()),
                "short".toCharArray(),
            )
        }
    }

    @Test
    fun `archive format validates password bounds minimum encrypted size and magic`() {
        val password = "correct horse battery staple".toCharArray()
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList()),
                CharArray(1_025) { 'x' },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.decrypt(ByteArray(49), CharArray(1_025) { 'x' })
        }
        val tooSmall = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(ByteArray(48), password)
        }
        assertEquals("Backup archive has an unsupported size", tooSmall.message)

        val valid = DesktopBackupArchive.encrypt(
            DesktopBackupData(DesktopUserPreferences(), emptyList()),
            password,
        )
        val invalidMagic = valid.copyOf().also { it[0] = 'X'.code.toByte() }
        val failure = assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(invalidMagic, password)
        }
        assertEquals("Backup archive format is not supported", failure.message)
    }

    @Test
    fun `encrypted backup rejects malformed FPTN token`() {
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList(), fptnToken = "fptn:invalid"),
                "correct horse battery staple".toCharArray(),
            )
        }
    }

    @Test
    fun `version one through four archives remain readable`() {
        val password = "correct horse battery staple".toCharArray()
        val common = JSONObject()
            .put("appMode", "SIMPLE")
            .put(
                "preferences",
                JSONObject()
                    .put("autoConnect", false)
                    .put("engineAutoPriority", DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY.joinToString(",")),
            )
            .put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
        val versionOne = JSONObject(common.toString()).put("version", 1)
        val versionTwo = JSONObject(common.toString())
            .put("version", 2)
            .put("masqueProfile", JSONObject.NULL)
        val versionThreeFptn = JSONObject(versionTwo.toString())
            .put("version", 3)
            .put("fptnToken", FPTN_TOKEN)
        val versionThreeMasterDns = JSONObject(versionTwo.toString())
            .put("version", 3)
            .put(
                "masterDns",
                JSONObject()
                    .put("configToml", MASTER_DNS_TOML)
                    .put("resolvers", JSONArray().put("1.1.1.1"))
            )
        val versionFour = JSONObject(versionThreeFptn.toString())
            .put("version", 4)
            .put(
                "masterDns",
                JSONObject()
                    .put("configToml", MASTER_DNS_TOML)
                    .put("resolvers", JSONArray().put("1.1.1.1"))
            )

        val restoredV1 = DesktopBackupArchive.decrypt(legacyArchive(versionOne.toString(), 1, password), password)
        val restoredV2 = DesktopBackupArchive.decrypt(legacyArchive(versionTwo.toString(), 2, password), password)
        val restoredV3Fptn = DesktopBackupArchive.decrypt(
            legacyArchive(versionThreeFptn.toString(), 3, password), password,
        )
        val restoredV3MasterDns = DesktopBackupArchive.decrypt(
            legacyArchive(versionThreeMasterDns.toString(), 3, password), password,
        )
        val restoredV4 = DesktopBackupArchive.decrypt(legacyArchive(versionFour.toString(), 4, password), password)

        assertEquals(setOf(BackupCategory.CORE), restoredV1.categories)
        assertEquals(setOf(BackupCategory.CORE, BackupCategory.MASQUE), restoredV2.categories)
        assertFalse(restoredV1.containsSubscriptionSection)
        assertFalse(restoredV2.containsFptnTokenSection)
        assertTrue(restoredV3Fptn.containsFptnTokenSection)
        assertFalse(restoredV3MasterDns.containsFptnTokenSection)
        assertNull(restoredV1.fptnToken)
        assertNull(restoredV2.fptnToken)
        assertEquals(null, restoredV1.masqueProfileJson)
        assertEquals(null, restoredV2.masqueProfileJson)
        assertEquals(FPTN_TOKEN, restoredV3Fptn.fptnToken)
        assertNull(restoredV3MasterDns.fptnToken)
        assertEquals(FPTN_TOKEN, restoredV4.fptnToken)
        assertTrue(restoredV1.subscriptionGroups.isEmpty())
        assertTrue(restoredV2.subscriptionGroups.isEmpty())
        assertTrue(restoredV3Fptn.subscriptionGroups.isEmpty())
        assertTrue(restoredV3MasterDns.subscriptionGroups.isEmpty())
        assertTrue(restoredV4.subscriptionGroups.isEmpty())
    }

    @Test
    fun `legacy interface choices restore identical preferences`() {
        val password = "correct horse battery staple".toCharArray()
        for (mode in listOf("SIMPLE", "EXPERT")) {
            val document = versionSixDocument().put("appMode", mode)
            val restored = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
            val expected = DesktopBackupArchive.decrypt(
                legacyArchive(versionSixDocument().toString(), 6, password), password,
            )
            assertEquals(expected, restored)
        }
    }

    @Test
    fun `version five rejects malformed subscription groups`() {
        val password = "correct horse battery staple".toCharArray()
        val malformed = JSONObject()
            .put("version", 5)
            .put("appMode", "SIMPLE")
            .put("preferences", JSONObject().put("autoConnect", false).put("engineAutoPriority", ""))
            .put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
            .put("masqueProfile", JSONObject.NULL)
            .put("fptnToken", JSONObject.NULL)
            .put("masterDns", JSONObject().put("configToml", "").put("resolvers", JSONArray()))
            .put("subscriptionGroups", JSONArray().put(JSONObject().put("id", "missing-fields")))

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(malformed.toString(), 5, password), password)
        }
    }

    @Test
    fun `version six rejects malformed subscription group field types`() {
        val password = "correct horse battery staple".toCharArray()
        val validDocument = versionSixDocument(JSONArray())
            .put("subscriptionGroups", JSONArray().put(subscriptionGroupJson()))
        val restored = DesktopBackupArchive.decrypt(legacyArchive(validDocument.toString(), 6, password), password)

        assertEquals(listOf("group-1"), restored.subscriptionGroups.map(DesktopSubscriptionGroup::id))

        val malformedGroups = listOf(
            "subscription ID must be a string" to subscriptionGroupJson().put("id", 7),
            "TLS flag must be a boolean" to subscriptionGroupJson().put("allowInsecureTls", "false"),
            "update delay must fit an integer" to
                subscriptionGroupJson().put("autoUpdateDelayMinutes", Int.MAX_VALUE.toLong() + 1L),
            "timestamps must be exact integers" to subscriptionGroupJson().put("lastUpdated", 1.5),
            "refresh error must be null or a string" to subscriptionGroupJson().put("lastRefreshErrorCode", false),
            "profile entries must be objects" to
                subscriptionGroupJson().put("profiles", JSONArray().put("not-an-object")),
            "profile fields must have supported types" to subscriptionGroupJson().put(
                "profiles",
                JSONArray().put(JSONObject().put("id", 7).put("name", "Profile").put("profileJson", "{}")),
            ),
            "group fields must be allowlisted" to subscriptionGroupJson().put("unsupported", true),
        )

        malformedGroups.forEach { (description, group) ->
            val document = versionSixDocument(JSONArray()).put("subscriptionGroups", JSONArray().put(group))

            assertThrows(
                java.io.IOException::class.java,
                { DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password) },
                description,
            )
        }

        val tooManyProfiles = subscriptionGroupJson().put(
            "profiles",
            JSONArray().apply {
                repeat(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP + 1) { put(JSONObject()) }
            },
        )
        val tooManyGroups = JSONArray().apply {
            repeat(DesktopSubscriptionStore.MAX_GROUPS + 1) { put(JSONObject()) }
        }
        val tooLargeSubscriptionJson = subscriptionGroupJson()
            .put("name", "x".repeat(4 * 1024 * 1024))

        listOf(
            "profile count over limit" to JSONArray().put(tooManyProfiles),
            "group count over limit" to tooManyGroups,
            "subscription payload byte size over limit" to JSONArray().put(tooLargeSubscriptionJson),
        ).forEach { (description, groups) ->
            assertThrows(java.io.IOException::class.java, {
                DesktopBackupArchive.decrypt(
                    legacyArchive(versionSixDocument().put("subscriptionGroups", groups).toString(), 6, password),
                    password,
                )
            }, description)
        }
    }

    @Test
    fun `version five backups preserve URnetwork and remove unavailable desktop engines`() {
        val password = "correct horse battery staple".toCharArray()
        val legacyPreferences = JSONObject()
            .put("autoConnect", false)
            .put("manualEngineId", "TGWSS")
            .put(
                "engineAutoPriority",
                listOf("WARP", "URNETWORK", "BYEDPI", "GFVPN", "TGWSS").joinToString(","),
            )
        val archiveData = JSONObject()
            .put("version", 5)
            .put("appMode", "SIMPLE")
            .put("preferences", legacyPreferences)
            .put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
            .put("masqueProfile", JSONObject.NULL)
            .put("fptnToken", JSONObject.NULL)
            .put("masterDns", JSONObject().put("configToml", "").put("resolvers", JSONArray()))
            .put("subscriptionGroups", JSONArray())

        val restored = DesktopBackupArchive.decrypt(legacyArchive(archiveData.toString(), 5, password), password)

        assertNull(restored.preferences.manualEngineId)
        assertEquals(listOf("WARP", "URNETWORK", "BYEDPI", "GFVPN"), restored.preferences.engineAutoPriority)
        assertEquals(DesktopByeDpiSettings(), restored.byeDpiSettings)
    }

    @Test
    fun `version six decode normalizes legacy engine ids and split tunnel mode`() {
        val password = "correct horse battery staple".toCharArray()
        val preferences = JSONObject()
            .put("autoConnect", true)
            .put("manualEngineId", "TGWSS")
            .put("engineAutoPriority", listOf("WARP", "GFVPN", "TGWSS").joinToString(","))
            .put("splitTunnelMode", "FUTURE_MODE")
            .put("desktopProxyChainEnabled", true)
        val document = versionSixDocument().put("preferences", preferences)

        val restored = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)

        assertNull(restored.preferences.manualEngineId)
        assertEquals(
            listOf(DesktopEngineOption.WARP.name, DesktopEngineOption.GFVPN.name),
            restored.preferences.engineAutoPriority,
        )
        assertEquals(DesktopSplitTunnelMode.ALL, restored.preferences.splitTunnelMode)
        assertFalse(restored.preferences.autoConnect)
        assertTrue(restored.preferences.desktopProxyChainEnabled)
        assertEquals(DEFAULT_FPTN_SNI_DOMAIN, restored.preferences.fptnSniDomain)
    }

    @Test
    fun `legacy removed engine selection never connects after backup restore`() {
        val password = "correct horse battery staple".toCharArray()
        val preferences = JSONObject()
            .put("autoConnect", true)
            .put("manualEngineId", " MasterDns ")
            .put("lastEngineId", "mAsTeRdNs")
            .put("selectedServerId", "old")
            .put("engineAutoPriority", "MasterDns ,WARP,FPTN")
            .put("ipv6Enabled", true)
        val document = versionSixDocument().put("preferences", preferences)
        val restored = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)

        assertNull(restored.preferences.manualEngineId)
        assertNull(restored.preferences.lastEngineId)
        assertNull(restored.preferences.selectedServerId)
        assertFalse(restored.preferences.autoConnect)
        assertTrue(restored.preferences.ipv6Enabled)
        assertEquals(listOf("WARP", "FPTN"), restored.preferences.engineAutoPriority)
    }

    @Test
    fun `version six decode rejects unknown desktop engines malformed types and DNS ids`() {
        val password = "correct horse battery staple".toCharArray()
        val malformedPreferences = listOf(
            "unsupported manual engine" to JSONObject()
                .put("autoConnect", false)
                .put("manualEngineId", "UNKNOWN_ENGINE"),
            "unsupported auto priority entry" to JSONObject()
                .put("autoConnect", false)
                .put("engineAutoPriority", "WARP,UNKNOWN_ENGINE"),
            "non-boolean autoConnect" to JSONObject()
                .put("autoConnect", "false"),
            "unknown DNS preset" to JSONObject()
                .put("autoConnect", false)
                .put("dnsPresetId", "not-a-preset"),
            "invalid FPTN SNI" to JSONObject()
                .put("fptnSniDomain", "invalid domain"),
        )

        malformedPreferences.forEach { (description, preferences) ->
            val document = versionSixDocument().put("preferences", preferences)
            val failure = assertThrows(java.io.IOException::class.java, {
                DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
            }, description)
            assertEquals("Backup preferences are invalid", failure.message, description)
        }

        val invalidMasterDnsMatrix = listOf(
            "MasterDNS must be an object" to "not-an-object",
            "MasterDNS fields must be allowlisted" to masterDnsJson().put("unknown", true),
            "MasterDNS TOML must be a string" to masterDnsJson().put("configToml", 5),
            "MasterDNS resolvers must be an array" to masterDnsJson().put("resolvers", "resolver.example"),
            "MasterDNS resolver entries must be strings" to
                masterDnsJson().put("resolvers", JSONArray().put(5)),
        )
        invalidMasterDnsMatrix.forEach { (description, masterDns) ->
            val document = versionSixDocument().put("masterDns", masterDns)
            assertThrows(java.io.IOException::class.java, {
                DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
            }, description)
        }
    }

    @Test
    fun `version six rejects invalid ByeDPI whitelist settings`() {
        val password = "correct horse battery staple".toCharArray()
        val invalidSettings = DesktopByeDpiSettings(
            hostsMode = DesktopByeDpiHostsMode.WHITELIST,
            hosts = emptyList(),
        )
        val malformed = JSONObject()
            .put("version", 6)
            .put("appMode", "SIMPLE")
            .put("preferences", JSONObject().put("autoConnect", false))
            .put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
            .put("masqueProfile", JSONObject.NULL)
            .put("fptnToken", JSONObject.NULL)
            .put("masterDns", JSONObject().put("configToml", "").put("resolvers", JSONArray()))
            .put("subscriptionGroups", JSONArray())
            .put(
                "byeDpiSettings",
                JSONObject()
                    .put("args", invalidSettings.args)
                    .put("hostsMode", invalidSettings.hostsMode.name)
                    .put("hosts", JSONArray(invalidSettings.hosts)),
            )

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(malformed.toString(), 6, password), password)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList(), byeDpiSettings = invalidSettings),
                password,
            )
        }

        val invalidSettingsMatrix = listOf(
            "unsupported settings key" to validByeDpiSettings().put("extra", true),
            "args must be a string" to validByeDpiSettings().put("args", 7),
            "hosts mode must be a string" to validByeDpiSettings().put("hostsMode", 7),
            "hosts must be an array" to validByeDpiSettings().put("hosts", "example.org"),
            "host entries must be strings" to
                validByeDpiSettings().put("hosts", JSONArray().put(7)),
            "hosts mode must be supported" to validByeDpiSettings().put("hostsMode", "FUTURE_MODE"),
            "arguments must be supported" to validByeDpiSettings().put("args", "--unsupported"),
        )
        invalidSettingsMatrix.forEach { (description, settings) ->
            val document = versionSixDocument().put("byeDpiSettings", settings)
            assertThrows(java.io.IOException::class.java, {
                DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
            }, description)
        }
    }

    @Test
    fun `backup enforces subscription group count limit`() {
        val groups = (0..DesktopSubscriptionStore.MAX_GROUPS).map { index ->
            DesktopSubscriptionGroup(
                id = "subscription-$index",
                name = "Group $index",
                url = "https://example.com/$index",
                userOrder = index,
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList(), subscriptionGroups = groups),
                "correct horse battery staple".toCharArray(),
            )
        }
    }

    @Test
    fun `default exports omit the probe timeout unknown to legacy desktop readers`() {
        val defaults = DesktopUserPreferences(languageTag = "ru")
        val legacy = DesktopBackupArchive.encodePreferences(defaults)
        assertFalse(legacy.has("singboxProbeTimeoutSeconds"))
        assertEquals("ru", legacy.getString("languageTag"))
        val custom = DesktopBackupArchive.encodePreferences(defaults.copy(singboxProbeTimeoutSeconds = 8))
        assertEquals("8", custom.getString("singboxProbeTimeoutSeconds"))
    }

    @Test
    fun `write and read use a private encrypted archive`() {
        val target = directory.resolve("backup.ozbk")
        val password = "correct horse battery staple".toCharArray()
        val data = DesktopBackupData(
            DesktopUserPreferences(
                languageTag = "en", singboxSortByName = true, singboxProbeTimeoutSeconds = 8,
                urNetworkPerformance = ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings(
                    ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow.SPEED, true, false,
                ),
                urNetworkLocation = ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice(
                    "11111111-1111-4111-8111-111111111111", "Germany", "country", "DE",
                ),
            ),
            listOf(warpSlot()),
        )

        DesktopBackupArchive.write(target, data, password)
        val restored = DesktopBackupArchive.read(target, password)

        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(target),
            )
        }
    }

    @Test
    fun `restore rejects malformed WARP entries even after a valid first slot`() {
        val password = "archive test password".toCharArray()
        val first = warpEntry()
        val cases = listOf(
            JSONObject.NULL,
            warpEntry().put("id", false),
            warpEntry().put("name", 17),
            warpEntry().put("config", JSONArray()),
            warpEntry(config = "not a WARP configuration"),
            warpEntry(id = "not-a-uuid"),
            warpEntry(id = first.getString("id")),
            warpEntry(name = "Я".repeat(65)),
        )
        cases.forEachIndexed { index, entry ->
            val document = versionSixDocument(JSONArray().put(first).put(entry))
            val bytes = legacyArchive(document.toString(), 6, password)
            val failure =
                assertThrows(java.io.IOException::class.java) { DesktopBackupArchive.decrypt(bytes, password) }
            assertEquals("Backup WARP profile is invalid", failure.message, "case $index")
        }
    }

    @Test
    fun `WARP count is bounded on export and restore before individual profiles are processed`() {
        val password = "archive test password".toCharArray()
        val slot = warpSlot()
        val data = DesktopBackupData(DesktopUserPreferences(), List(51) { slot })
        val export = assertThrows(IllegalArgumentException::class.java) { DesktopBackupArchive.encrypt(data, password) }
        assertEquals("Too many WARP profiles in backup", export.message)
        val document = versionSixDocument(JSONArray(List(51) { JSONObject() }))
        val bytes = legacyArchive(document.toString(), 6, password)
        val restore = assertThrows(java.io.IOException::class.java) { DesktopBackupArchive.decrypt(bytes, password) }
        assertEquals("Backup has too many WARP profiles", restore.message)
    }

    private fun warpSlot(name: String = "Main"): DesktopWarpProfileSlot {
        val profile = when (val parsed = ru.ozero.desktop.engines.warp.DesktopWarpProfile.parse(WARP_CONFIG)) {
            is ru.ozero.desktop.engines.warp.DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test WARP profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), name, profile)
    }

    private fun validByeDpiSettings(): JSONObject = JSONObject()
        .put("args", DesktopByeDpiSettings.DEFAULT_ARGS)
        .put("hostsMode", DesktopByeDpiHostsMode.DISABLED.name)
        .put("hosts", JSONArray())

    private fun masterDnsJson(): JSONObject = JSONObject()
        .put("configToml", "")
        .put("resolvers", JSONArray())

    private fun warpEntry(
        id: String = UUID.randomUUID().toString(),
        name: String = "Main",
        config: String = WARP_CONFIG,
    ): JSONObject = JSONObject().put("id", id).put("name", name).put("config", config)

    private fun subscriptionGroup(): DesktopSubscriptionGroup {
        val profileJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"vless","server":"node.example","server_port":443,
             "uuid":"123e4567-e89b-12d3-a456-426614174000"}]}
        """.trimIndent().replace("node.example", "subscription-profile-secret.example")
        return DesktopSubscriptionGroup(
            id = "subscription-group",
            name = "Private subscription",
            url = "https://example.com/sub?token=subscription-url-secret",
            allowInsecureTls = true,
            autoUpdate = false,
            autoUpdateDelayMinutes = 720,
            lastUpdated = 1_700_000_000_000L,
            lastAttemptAt = 1_700_000_000_100L,
            lastRefreshErrorCode = "tls_certificate",
            serverCount = 1,
            bytesUsed = 100,
            bytesRemaining = 200,
            expiryDate = 1_800_000_000L,
            userOrder = 0,
            profiles = listOf(
                DesktopSubscriptionProfile(
                    id = DesktopSubscriptionStore.profileId("subscription-group", profileJson),
                    name = "Private node",
                    profileJson = profileJson,
                ),
            ),
        )
    }

    private companion object {
        private fun fptnToken(username: String, password: String): String {
            val json = JSONObject()
                .put("username", username)
                .put("password", password)
                .put(
                    "servers",
                    JSONArray().put(JSONObject().put("name", "Test").put("host", "198.51.100.8").put("port", 443)),
                )
                .toString()
            return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        }

        val PRIVATE_KEY = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        const val MAX_ARCHIVE_BYTES = 6_300_128
        const val MAX_PROFILE_BYTES = 65_536
        const val SINGBOX_UUID = "123e4567-e89b-12d3-a456-426614174000"
        const val FPTN_USERNAME = "fptn-user-secret"
        const val FPTN_PASSWORD = "fptn-password-secret"
        val FPTN_TOKEN = fptnToken(FPTN_USERNAME, FPTN_PASSWORD)
        const val MASQUE_PROFILE_JSON =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"masque-secret-token"}"""
        const val MASTER_DNS_TOML = "ENCRYPTION_KEY = \"masterdns-encryption-secret\"\nDOMAINS = [\"example.com\"]"
        val WARP_CONFIG = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.64.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
        """
        const val SINGBOX_JSON = """
            {
              "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
              "outbounds": [{"type": "vless", "server": "proxy.example.com", "server_port": 443,
                "uuid": "$SINGBOX_UUID"}]
            }
        """
    }
}
