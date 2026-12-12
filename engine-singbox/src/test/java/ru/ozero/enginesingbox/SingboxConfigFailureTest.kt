package ru.ozero.enginesingbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.WireGuardOutboundConfig
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryFailureCategory
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class SingboxConfigFailureTest {
    private val store = mockk<DataStore<Preferences>>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>()
    private val engine = SingboxEngine(mockk<Context>(), store, profiles, chain)
    private val selected = longPreferencesKey("singbox_selected_profile_id")
    private val bean = VLESSBean().apply {
        uuid = "12345678-1234-1234-1234-123456789abc"
        serverAddress = "node.example"
        serverPort = 443
        type = "tcp"
        security = "none"
    }
    private val config = EngineConfig.Singbox(KryoSerializer.serialize(bean), SingboxEngine.PROTOCOL_VLESS)
    private val auto = config.copy(autoSelectBeanBlobs = listOf(config.beanBlob), autoSelectProfileIds = listOf(51L))

    @AfterEach
    fun restoreBuilders() {
        unmockkObject(PersistedProfileRecovery, ConfigBuilder)
    }

    @Test
    fun `recovery categories survive both entry points without leaking profile data`() = runTest {
        mockkObject(PersistedProfileRecovery)
        for (category in RecoveryFailureCategory.entries) {
            every { PersistedProfileRecovery.recover(any(), any<Int>()) } returns RecoveryResult.Failure(
                category,
                emptyList(),
            )
            rejected(config, "config failed: $category", "chain recovery failed: $category")
        }
    }

    @Test
    fun `canonicalization failures reject the only automatic candidate and stop manual starts`() = runTest {
        restoreProfile()
        every { ConfigBuilder.canonicalBean(any()) } throws IllegalArgumentException("private data")
        rejected(config, "config failed: CANONICALIZATION", "chain canonicalization failed")
        rejected(auto, "config failed: NO_SUPPORTED_AUTO_PROFILE", "chain auto-select rejected")
    }

    @Test
    fun `unsupported canonical settings expose only the support error`() = runTest {
        restoreProfile()
        val error = BeanSupportError.UNSUPPORTED_SECURITY
        every { ConfigBuilder.supportDecisionCanonical(any()) } returns BeanSupportDecision.Unsupported(error)
        rejected(config, "profile rejected: $error", "chain selected profile rejected: $error")
        rejected(auto, "config failed: NO_SUPPORTED_AUTO_PROFILE", "chain auto-select rejected")
    }

    @Test
    fun `generation faults return stable failures for manual and automatic starts`() = runTest {
        restoreProfile()
        val error = IllegalArgumentException("private data")
        every { ConfigBuilder.buildSingboxConfigFromCanonical(any(), any(), any(), any()) } throws error
        every { ConfigBuilder.buildChainConfigFromCanonical(any(), any(), any(), any(), any()) } throws error
        every { ConfigBuilder.buildSingboxAutoConfig(any(), any(), any(), any()) } throws error
        every { ConfigBuilder.buildAutoChainConfig(any(), any(), any(), any(), any()) } throws error
        rejected(config, "config failed: GENERATION", "chain generation failed")
        rejected(auto, "config failed: GENERATION", "chain auto generation failed")
    }

    @Test
    fun `wireguard generation failure never falls back to the selected profile`() = runTest {
        val wg = WireGuardOutboundConfig("private", "public", "edge.example", 51820, listOf("192.0.2.4/32"))
        mockkObject(ConfigBuilder)
        every { ConfigBuilder.buildWireGuardChainConfig(any(), any(), any(), any(), any()) } throws
            IllegalArgumentException("private")
        val proxy = config.copy(wireGuardConfig = wg, proxyMode = true)
        assertEquals(StartResult.Failure("chain wireguard generation failed"), engine.start(proxy, Upstream.None))
    }

    @Test
    fun `proxy snapshot fails while chain membership keeps changing then recovers`() {
        every { store.data } returns flowOf(mutablePreferencesOf(selected to 1L))
        val profile = ProxyProfile(1, 1, "profile", config.beanBlob, config.protocolType)
        coEvery { profiles.getById(1L) } returns profile
        var calls = 0
        coEvery { chain.getAll() } answers {
            if (++calls % 2 == 1) emptyList() else listOf(ProxyChainStep(profileId = 2L, userOrder = 0))
        }
        assertNull(engine.buildProxyConfig(null))
        assertEquals(16, calls)
        coEvery { chain.getAll() } returns emptyList()
        val restored = assertIs<EngineConfig.Singbox>(engine.buildProxyConfig(null))
        assertEquals(1L, restored.profileId)
        assertEquals(emptyList(), restored.chainProfileIds)
    }

    @Test
    fun `automatic selection omits recovered profiles failing canonicalization or support checks`() = runTest {
        restoreProfile()
        every { store.data } returns flowOf(mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO))
        val profile = ProxyProfile(1, 1, "profile", config.beanBlob, config.protocolType)
        every { profiles.getAutoCandidatesFlow(any()) } returns flowOf(listOf(profile))
        val canonical = ConfigBuilder.canonicalBean(bean)
        every { ConfigBuilder.canonicalBean(any()) } throws IllegalStateException("profile")
        assertNull(engine.buildProxyConfigAwaitingStorage(null))
        every { ConfigBuilder.canonicalBean(any()) } returns canonical
        every { ConfigBuilder.supportDecisionCanonical(any()) } returns
            BeanSupportDecision.Unsupported(BeanSupportError.UNSUPPORTED_SECURITY)
        assertNull(engine.buildProxyConfigAwaitingStorage(null))
    }

    private fun restoreProfile() {
        val recovered = PersistedProfileRecovery.recover(config.beanBlob, config.protocolType)
        assertIs<RecoveryResult.Success>(recovered)
        mockkObject(PersistedProfileRecovery, ConfigBuilder)
        every { PersistedProfileRecovery.recover(any(), any<Int>()) } returns recovered
    }

    private suspend fun rejected(input: EngineConfig.Singbox, tun: String, proxy: String) {
        assertEquals(StartResult.Failure(tun), engine.start(input, Upstream.None))
        assertEquals(StartResult.Failure(proxy), engine.start(input.copy(proxyMode = true), Upstream.None))
    }
}
