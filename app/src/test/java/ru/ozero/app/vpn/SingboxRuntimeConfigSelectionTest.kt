package ru.ozero.app.vpn

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.di.SingboxModule
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxroom.entity.ProxyChainStep
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRuntimeConfigSelectionTest : RuntimeConfigRestartObserverFixture() {
    @Test
    fun `singbox selected deletion suppresses incomplete Room snapshot and restarts once after selection clears`() =
        runTest(dispatcher) {
            val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
            val profiles = MutableStateFlow(listOf(proxyProfile(id = 1, blob = validSingboxBlob(1))))
            val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
                dataStore = flowDataStore(prefs),
                profileDao = fakeProfileDao(profiles),
                proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
                settingsRepository = staticSettingsRepository(),
            )
            val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
            val restarts = mutableListOf<String>()
            EngineRuntimeConfigRestartObserver(setOf(provider)).start(
                scope = observerScope(),
                exceptionHandler = CoroutineExceptionHandler { _, _ -> },
                state = state,
                restart = { reason -> restarts.add(reason).let { true } },
            )
            runCurrent()

            profiles.value = emptyList()
            runCurrent()
            assertTrue(restarts.isEmpty())
            prefs.value = mutablePreferencesOf()
            runCurrent()

            assertEquals(listOf("${provider.restartReason} profileId=unknown"), restarts)
        }

    @Test
    fun `singbox runtime provider resolves selected profile from dao when flow cache misses`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(proxyProfile(id = 2, blob = byteArrayOf(2))),
        )
        val profileDao = fakeProfileDao(
            flow = profiles,
            lookupById = { id -> proxyProfile(id = id, blob = byteArrayOf(9)) },
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = profileDao,
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )

        val fingerprint = provider.changes.first()

        assertEquals(
            SingboxRuntimeFingerprint(
                selectedProfileId = 1L,
                selectedProfile = RuntimeProfilePayload(1L, 0, listOf(9.toByte())),
                autoSelectProfiles = emptyList(),
                chainProfiles = emptyList(),
                dnsServers = emptyList(),
                ipv6Enabled = false,
            ),
            fingerprint,
        )
    }

    @Test
    fun `singbox runtime provider ignores unrelated profile changes in manual mode`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(2)),
                proxyProfile(id = 9, blob = byteArrayOf(9)),
            ),
        )
        val chain = MutableStateFlow(
            listOf(ProxyChainStep(id = 1, profileId = 2, userOrder = 0)),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(2)),
            proxyProfile(id = 9, blob = byteArrayOf(7)),
        )
        val unrelatedChanged = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(8)),
            proxyProfile(id = 9, blob = byteArrayOf(7)),
        )
        val activeChainChanged = provider.changes.first()

        assertEquals(baseline, unrelatedChanged)
        assertNotEquals(unrelatedChanged, activeChainChanged)
    }

    @Test
    fun `singbox runtime provider keeps auto select profile order in fingerprint`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(singboxSelectedProfileKey to SingboxEngine.SELECTED_AUTO),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(2)),
            ),
        )
        val chain = MutableStateFlow(emptyList<ProxyChainStep>())
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 2, blob = validSingboxBlob(2)),
            proxyProfile(id = 1, blob = validSingboxBlob(1)),
        )
        val reordered = provider.changes.first()

        assertNotEquals(baseline, reordered)
    }

    @Test
    fun `warp runtime provider ignores active slot change while starting`() {
        val warpModule = readSource("src/main/java/ru/ozero/app/di/WarpModule.kt")

        assertTrue(warpModule.contains("override val includeStarting: Boolean = false"))
        assertTrue(warpModule.contains("override val replayAfterStarting: Boolean = false"))
    }

    @Test
    fun `singbox runtime provider replays startup edits after connected`() {
        val singboxModule = readSource("src/main/java/ru/ozero/app/di/SingboxModule.kt")

        assertTrue(singboxModule.contains("override val includeStarting: Boolean = false"))
        assertTrue(singboxModule.contains("override val replayAfterStarting: Boolean = true"))
    }

    @Test
    fun `singbox runtime provider includes every profile only in auto select mode`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(singboxSelectedProfileKey to SingboxEngine.SELECTED_AUTO),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 9, blob = validSingboxBlob(9)),
            ),
        )
        val chain = MutableStateFlow(emptyList<ProxyChainStep>())
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = validSingboxBlob(1)),
            proxyProfile(id = 9, blob = validSingboxBlob(7)),
        )
        val anyProfileChanged = provider.changes.first()

        assertNotEquals(baseline, anyProfileChanged)
    }

}
