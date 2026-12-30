package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryTest : SettingsRepositoryFixture() {
    @Test
    fun `emits defaults when DataStore is empty`() = runTest {
        val current = repository.settings.first()

        assertEquals(SettingsModel.DEFAULT, current)
        assertEquals(SplitTunnelMode.ALL, current.splitMode)
        assertFalse(current.ipv6Enabled)
        assertFalse(current.autoStart)
        assertEquals(TrafficMode.TUN, current.trafficMode)
        assertNull(current.manualEngine)
    }

    @Test
    fun `setSplitMode persists and emits new value`() = runTest {
        repository.setSplitMode(SplitTunnelMode.BYPASS_LAN)

        val current = repository.settings.first()
        assertEquals(SplitTunnelMode.BYPASS_LAN, current.splitMode)
    }

    @Test
    fun `setSplitMode allowlist and blocklist round-trip`() = runTest {
        repository.setSplitMode(SplitTunnelMode.ALLOWLIST)
        assertEquals(SplitTunnelMode.ALLOWLIST, repository.settings.first().splitMode)

        repository.setSplitMode(SplitTunnelMode.BLOCKLIST)
        assertEquals(SplitTunnelMode.BLOCKLIST, repository.settings.first().splitMode)
    }

    @Test
    fun `routing config size is measured in UTF-8 bytes and rejected updates preserve the previous value`() = runTest {
        val maximum = "é".repeat(262_144)
        repository.setRoutingConfigJson(maximum)
        assertEquals(maximum, repository.settings.first().routingConfigJson)
        assertFailsWith<IllegalArgumentException> { repository.setRoutingConfigJson(maximum + "x") }
        assertEquals(maximum, repository.settings.first().routingConfigJson)
        repository.setRoutingConfigJson(null)
        assertNull(repository.settings.first().routingConfigJson)
        assertNull(dataStore.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
    }

    @Test
    fun `setIpv6Enabled persists toggle`() = runTest {
        repository.setIpv6Enabled(true)
        assertTrue(repository.settings.first().ipv6Enabled)

        repository.setIpv6Enabled(false)
        assertFalse(repository.settings.first().ipv6Enabled)
    }

    @Test
    fun `setAutoStart persists toggle and notifies gateway`() = runTest {
        repository.setAutoStart(true)

        assertTrue(repository.settings.first().autoStart)
        assertEquals(listOf(true), autoStartGateway.invocations)

        repository.setAutoStart(false)
        assertFalse(repository.settings.first().autoStart)
        assertEquals(listOf(true, false), autoStartGateway.invocations)
    }

    @Test
    fun `setTrafficMode persists PROXY and round-trips back to TUN`() = runTest {
        repository.setTrafficMode(TrafficMode.PROXY)
        assertEquals(TrafficMode.PROXY, repository.settings.first().trafficMode)

        repository.setTrafficMode(TrafficMode.TUN)
        assertEquals(TrafficMode.TUN, repository.settings.first().trafficMode)
    }

    @Test
    fun `unknown traffic mode in DataStore falls back to TUN`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.TRAFFIC_MODE] = "WIRELESS"
        }

        assertEquals(TrafficMode.TUN, repository.settings.first().trafficMode)
    }

    @Test
    fun `unknown split mode in DataStore falls back to default`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.SPLIT_MODE] = "NOT_A_MODE"
        }

        val current = repository.settings.first()
        assertEquals(SettingsModel.DEFAULT_SPLIT_MODE, current.splitMode)
    }

    @Test
    fun `setKillswitchEnabled persists toggle`() = runTest {
        repository.setKillswitchEnabled(true)
        assertTrue(repository.settings.first().killswitchEnabled)

        repository.setKillswitchEnabled(false)
        assertFalse(repository.settings.first().killswitchEnabled)
    }
}
