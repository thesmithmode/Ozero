package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.MainDesktopActionFixture
import ru.ozero.desktop.policyDnsServerAddress

internal class DesktopBackupNetworkSettingsTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @CsvSource(
        "false,cf,ALL,AUTO,1.1.1.1",
        "true,yandex,BYPASS_LAN,SINGBOX,77.88.8.8",
        "false,adguard,BYPASS_LAN,WARP,94.140.14.14",
        "true,cf,ALL,AUTO,1.1.1.1",
    )
    fun `core restore preserves network and engine settings`(
        ipv6: Boolean,
        dns: String,
        split: DesktopSplitTunnelMode,
        engine: String,
        expectedDns: String,
    ) {
        val preferences = DesktopUserPreferences(
            ipv6Enabled = ipv6,
            dnsPresetId = dns,
            splitTunnelMode = split,
            manualEngineId = engine.takeUnless { it == "AUTO" },
            engineAutoPriority = listOf("SINGBOX", "WARP"),
            fptnSniDomain = "sni.example.org",
        )
        val data = DesktopBackupData(preferences, emptyList(), categories = setOf(BackupCategory.CORE))
        val password = "network backup test password".toCharArray()
        val archive = DesktopBackupArchive.encrypt(data, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertEquals(10, archive[4].toInt() and 0xff)
        assertEquals(setOf(BackupCategory.CORE), restored.categories)
        assertEquals(preferences, restored.preferences)
        assertFalse(restored.preferences.autoConnect)
        desktop.userPreferences = restored.preferences
        assertEquals(expectedDns, desktop.policyDnsServerAddress)
        assertEquals(ipv6, desktop.userPreferences.ipv6Enabled)
        assertEquals(split, desktop.userPreferences.splitTunnelMode)
    }
}
