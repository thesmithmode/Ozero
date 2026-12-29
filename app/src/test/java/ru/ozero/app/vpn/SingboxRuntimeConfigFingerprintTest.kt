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
import ru.ozero.singboxroom.entity.ProxyChainStep
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRuntimeConfigFingerprintTest : RuntimeConfigRestartObserverFixture() {
    @Test
    fun `singbox runtime provider fingerprints chain and profile dao changes`() = runTest(dispatcher) {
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
                proxyProfile(id = 3, blob = byteArrayOf(3)),
            ),
        )
        val chain = MutableStateFlow(
            listOf(
                ProxyChainStep(id = 1, profileId = 2, userOrder = 0),
                ProxyChainStep(id = 2, profileId = 3, userOrder = 1),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        chain.value = listOf(
            ProxyChainStep(id = 2, profileId = 3, userOrder = 0),
            ProxyChainStep(id = 1, profileId = 2, userOrder = 1),
        )
        val reordered = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(9)),
            proxyProfile(id = 3, blob = byteArrayOf(3)),
        )
        val profileChanged = provider.changes.first()

        assertNotEquals(baseline, reordered)
        assertNotEquals(reordered, profileChanged)
    }

    @Test
    fun `singbox runtime provider emits new fingerprint for active chain order and profile blob changes`() =
        runTest(dispatcher) {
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
                    proxyProfile(id = 3, blob = byteArrayOf(3)),
                ),
            )
            val chain = MutableStateFlow(
                listOf(
                    ProxyChainStep(id = 1, profileId = 2, userOrder = 0),
                    ProxyChainStep(id = 2, profileId = 3, userOrder = 1),
                ),
            )
            val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
                dataStore = flowDataStore(prefs),
                profileDao = fakeProfileDao(profiles),
                proxyChainDao = fakeProxyChainDao(chain),
                settingsRepository = staticSettingsRepository(),
            )

            val baseline = provider.changes.first()
            chain.value = listOf(
                ProxyChainStep(id = 2, profileId = 3, userOrder = 0),
                ProxyChainStep(id = 1, profileId = 2, userOrder = 1),
            )
            val reordered = provider.changes.first()
            profiles.value = listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(9)),
                proxyProfile(id = 3, blob = byteArrayOf(3)),
            )
            val profileChanged = provider.changes.first()

            assertNotEquals(baseline, reordered)
            assertNotEquals(reordered, profileChanged)
        }

    @Test
    fun `singbox runtime provider uses selected profile row blob over stale BEAN_KEY`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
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
            proxyProfile(id = 1, blob = byteArrayOf(9)),
            proxyProfile(id = 2, blob = byteArrayOf(2)),
        )
        val selectedProfileUpdated = provider.changes.first()

        assertNotEquals(baseline, selectedProfileUpdated)
    }

    @Test
    fun `singbox metadata refresh causes no restart and runtime refresh causes exactly one`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(listOf(proxyProfile(id = 1, blob = namedSingboxBlob("Original"))))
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

        profiles.value = listOf(proxyProfile(id = 1, blob = namedSingboxBlob("Renamed")))
        runCurrent()
        profiles.value = listOf(proxyProfile(id = 1, blob = validSingboxBlob(2)))
        runCurrent()

        assertEquals(listOf("${provider.restartReason} profileId=1"), restarts)
    }

    @Test
    fun `connected manual profile A switches through restart to config B`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
        val connectedProfileIds = mutableListOf(1L)
        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                val config = provider.changes.first() as SingboxRuntimeFingerprint
                connectedProfileIds += requireNotNull(config.selectedProfileId)
                true
            },
        )
        runCurrent()

        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 2L)
        runCurrent()

        assertEquals(listOf(1L, 2L), connectedProfileIds)
    }

    @Test
    fun `connected manual profile rapid B then C converges on config C`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
                proxyProfile(id = 3, blob = validSingboxBlob(3)),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
        val connectedProfileIds = mutableListOf(1L)
        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                val config = provider.changes.first() as SingboxRuntimeFingerprint
                connectedProfileIds += requireNotNull(config.selectedProfileId)
                true
            },
        )
        runCurrent()

        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 2L)
        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 3L)
        runCurrent()

        assertEquals(3L, connectedProfileIds.last())
    }

}
