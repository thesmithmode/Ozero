package ru.ozero.corebackup

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.BackupSerializerFixtures.minimalBackupData

class BackupCategoryTest {

    private val categoryBackupData = AppBackupData(
        exportedAt = "2026-06-05T10:11:12Z",
        settings = BackupSettings(
            splitMode = "ALLOWLIST",
            ipv6Enabled = true,
            autoStart = null,
            manualEngine = null,
            bydpiWinningArgs = null,
            urnetworkEnabled = null,
            urnetworkJwt = null,
            customDnsServers = null,
            hostsMode = null,
            hostsList = null,
            uiLocaleTag = null,
            appMode = null,
        ),
        urnetwork = BackupUrnetwork(
            byClientJwt = "client-jwt",
        ),
        warpSlots = listOf(
            BackupWarpSlot(
                id = "slot",
                name = "Slot",
                isActive = true,
                privateKey = "priv",
                publicKey = "pub",
                peerPublicKey = "peer-pub",
                peerEndpoint = "1.2.3.4:2408",
                interfaceAddressV4 = "172.16.0.2/32",
                interfaceAddressV6 = "2606:4700:110:8462::2/128",
                accountLicense = "",
                mtu = 1280,
                dnsServers = listOf("1.1.1.1"),
                keepaliveSeconds = 25,
                awgJc = 0,
                awgJmin = 0,
                awgJmax = 0,
                awgS1 = 0,
                awgS2 = 0,
                awgH1 = 0L,
                awgH2 = 0L,
                awgH3 = 0L,
                awgH4 = 0L,
            ),
        ),
        splitRules = listOf(
            BackupSplitRule(packageName = "com.example", isExcluded = true),
        ),
    )

    @Test
    fun `backup categories reflect present backup content`() {
        assertTrue(BackupCategory.GENERAL_SETTINGS.isPresentIn(categoryBackupData))
        assertTrue(BackupCategory.URNETWORK.isPresentIn(categoryBackupData))
        assertTrue(BackupCategory.WARP.isPresentIn(categoryBackupData))
        assertTrue(BackupCategory.SPLIT_TUNNEL.isPresentIn(categoryBackupData))
        assertFalse(BackupCategory.DNS_HOSTS.isPresentIn(categoryBackupData))
        assertFalse(BackupCategory.BYEDPI.isPresentIn(categoryBackupData))
        assertFalse(BackupCategory.STRATEGY.isPresentIn(categoryBackupData))
        assertEquals(
            setOf(
                BackupCategory.GENERAL_SETTINGS,
                BackupCategory.URNETWORK,
                BackupCategory.WARP,
                BackupCategory.SPLIT_TUNNEL,
            ),
            BackupCategory.availableIn(categoryBackupData),
        )
    }

    @Test
    fun `backup categories classify split mode as split tunnel`() {
        val data = minimalBackupData.copy(
            settings = BackupSettings(
                splitMode = "ALLOWLIST",
                ipv6Enabled = null,
                autoStart = null,
                manualEngine = null,
                bydpiWinningArgs = null,
                urnetworkEnabled = null,
                urnetworkJwt = null,
                customDnsServers = null,
                hostsMode = null,
                hostsList = null,
                uiLocaleTag = null,
                appMode = null,
            ),
            splitRules = emptyList(),
        )

        assertFalse(BackupCategory.GENERAL_SETTINGS.isPresentIn(data))
        assertTrue(BackupCategory.SPLIT_TUNNEL.isPresentIn(data))
        assertEquals(setOf(BackupCategory.SPLIT_TUNNEL), BackupCategory.availableIn(data))
    }

    @Test
    fun `backup categories detect every single settings bucket`() {
        assertEquals(
            setOf(BackupCategory.GENERAL_SETTINGS),
            BackupCategory.availableIn(minimalBackupData.copy(settings = emptySettings(autoStart = true))),
        )
        assertEquals(
            setOf(BackupCategory.DNS_HOSTS),
            BackupCategory.availableIn(minimalBackupData.copy(settings = emptySettings(hostsList = "127.0.0.1 x"))),
        )
        assertEquals(
            setOf(BackupCategory.BYEDPI),
            BackupCategory.availableIn(minimalBackupData.copy(settings = emptySettings(bydpiDefaultAccepted = true))),
        )
        assertEquals(
            setOf(BackupCategory.URNETWORK),
            BackupCategory.availableIn(minimalBackupData.copy(settings = emptySettings(urnetworkCountryCode = "DE"))),
        )
        assertEquals(
            setOf(BackupCategory.STRATEGY),
            BackupCategory.availableIn(minimalBackupData.copy(strategy = BackupStrategy())),
        )
        assertEquals(
            emptySet(),
            BackupCategory.availableIn(minimalBackupData),
        )
    }

    @Test
    fun `backup categories detect urnetwork nested fields independently`() {
        assertEquals(
            setOf(BackupCategory.URNETWORK),
            BackupCategory.availableIn(minimalBackupData.copy(urnetwork = BackupUrnetwork(devicePubkey = "pub"))),
        )
        assertEquals(
            setOf(BackupCategory.URNETWORK),
            BackupCategory.availableIn(minimalBackupData.copy(urnetwork = BackupUrnetwork(fixedIpSize = false))),
        )
        assertEquals(
            setOf(BackupCategory.URNETWORK),
            BackupCategory.availableIn(
                minimalBackupData.copy(
                    urnetwork = BackupUrnetwork(selectedLocation = BackupUrnetworkLocation("DE", null, null)),
                ),
            ),
        )
    }

    private fun emptySettings(
        autoStart: Boolean? = null,
        hostsList: String? = null,
        bydpiDefaultAccepted: Boolean? = null,
        urnetworkCountryCode: String? = null,
    ) = BackupSettings(
        splitMode = null,
        ipv6Enabled = null,
        autoStart = autoStart,
        manualEngine = null,
        bydpiWinningArgs = null,
        urnetworkEnabled = null,
        urnetworkJwt = null,
        customDnsServers = null,
        hostsMode = null,
        hostsList = hostsList,
        uiLocaleTag = null,
        appMode = null,
        bydpiDefaultAccepted = bydpiDefaultAccepted,
        urnetworkCountryCode = urnetworkCountryCode,
    )
}
