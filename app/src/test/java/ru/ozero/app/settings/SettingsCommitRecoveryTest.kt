package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsCommitRecoveryTest {
    private val notifications = mutableListOf<Boolean>()
    private val prepared = CompletableDeferred<Unit>()
    private var commitGate: CompletableDeferred<Unit>? = null
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(preferencesOf())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            prepared.complete(Unit)
            yield()
            commitGate?.await()
            data.value = next
            return next
        }
    }

    private fun reopen() = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) {
                notifications += enabled
            }
        },
    )

    @Test
    fun cancelledPendingCommitNeverPublishesOrChangesBootReceiverAndRetrySucceeds() = runTest {
        val repository = reopen()
        commitGate = CompletableDeferred()
        val writing = launch { repository.setAutoStart(true) }
        prepared.await()
        assertFalse(repository.settings.first().autoStart)
        writing.cancelAndJoin()
        assertTrue(notifications.isEmpty())
        assertNull(store.data.value[SettingsKeys.AUTO_START])
        commitGate = null
        repository.setAutoStart(true)
        assertTrue(reopen().settings.first().autoStart)
        assertEquals(listOf(true), notifications)
    }

    @Test
    fun reopenedRepositoryRetainsIndependentEngineAndTrafficChoicesAcrossSuspendedWrites() = runTest {
        val repository = reopen()
        val ui = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 7)
        repository.setSplitMode(SplitTunnelMode.ALLOWLIST)
        repository.setIpv6Enabled(true)
        repository.setTrafficMode(TrafficMode.PROXY)
        repository.setUrnetworkEnabled(true)
        repository.setUrnetworkJwt("session")
        repository.setUrnetworkCountryCode(" de ")
        repository.setByedpiWinningArgs("-K")
        repository.setByedpiDefaultAccepted(true)
        repository.setByedpiUseUiMode(false)
        repository.setByedpiUiSettings(ui)
        repository.setHostsMode(HostsMode.WHITELIST)
        repository.setHosts(listOf(" example.org ", "bad host"))
        repository.setCustomDnsServers(listOf(" 192.0.2.1 ", "bad", "2001:db8::1"))
        repository.setUiLocaleTag("de-DE")
        repository.setAppMode(AppMode.EXPERT)
        repository.setKillswitchEnabled(true)
        repository.setAlwaysOnBannerDismissed(true)
        val expected = SettingsModel(
            splitMode = SplitTunnelMode.ALLOWLIST,
            ipv6Enabled = true,
            trafficMode = TrafficMode.PROXY,
            urnetworkEnabled = true,
            urnetworkJwt = "session",
            urnetworkCountryCode = "DE",
            byedpiWinningArgs = "-K",
            byedpiDefaultAccepted = true,
            byedpiUseUiMode = false,
            byedpiUiSettings = ui,
            hostsMode = HostsMode.WHITELIST,
            hosts = listOf("example.org"),
            customDnsServers = listOf("192.0.2.1", "2001:db8::1"),
            uiLocaleTag = "de-DE",
            appMode = AppMode.EXPERT,
            killswitchEnabled = true,
            alwaysOnBannerDismissed = true,
        )
        assertEquals(expected, reopen().settings.first())
        repository.setUrnetworkCountryCode("U1")
        repository.setUrnetworkJwt(null)
        repository.setUiLocaleTag(" ")
        repository.setByedpiWinningArgs(null)
        assertEquals(
            expected.copy(
                urnetworkCountryCode = null, urnetworkJwt = null, uiLocaleTag = null, byedpiWinningArgs = null,
            ),
            reopen().settings.first(),
        )
    }

    @Test
    fun malformedPersistedCountryAndDnsDoNotDiscardUsableEntriesOrEnableStandaloneEngines() = runTest {
        for (invalid in listOf("DEU", "x1", " ", "3A")) {
            store.data.value = preferencesOf(
                SettingsKeys.URNETWORK_COUNTRY_CODE to invalid,
                SettingsKeys.CUSTOM_DNS_SERVERS to " ,invalid, 192.0.2.4 , , 2001:db8::1 , 300.1.1.1",
                SettingsKeys.ENGINE_AUTO_PRIORITY to "TGWSS,OPERA,WARP,UNKNOWN,WARP",
            )
            val model = reopen().settings.first()
            assertNull(model.urnetworkCountryCode)
            assertEquals(listOf("192.0.2.4", "2001:db8::1"), model.customDnsServers)
            assertEquals(EngineId.WARP, model.engineAutoPriority.first())
            assertFalse(model.engineAutoPriority.any { it.name == "TGWSS" })
            assertFalse(EngineId.OPERA in model.engineAutoPriority)
            assertEquals(1, model.engineAutoPriority.count { it == EngineId.WARP })
        }
    }

    @Test
    fun operaConsentRestoresMissingEngineWithoutReorderingExplicitChoices() = runTest {
        store.data.value = preferencesOf(
            SettingsKeys.OPERA_AUTO_ENABLED to true,
            SettingsKeys.ENGINE_AUTO_PRIORITY to "FPTN,WARP",
        )
        val priority = reopen().settings.first().engineAutoPriority
        assertEquals(listOf(EngineId.FPTN, EngineId.WARP), priority.take(2))
        assertEquals(1, priority.count { it == EngineId.OPERA })
        assertFalse(priority.any { it.name == "TGWSS" })
    }
}
