package ru.ozero.enginesingbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNull

class ManualProfileRuntimeTest {
    private val store = mockk<DataStore<Preferences>>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chains = mockk<ProxyChainDao>()
    private val engine = SingboxEngine(mockk<Context>(), store, profiles, chains)
    private val profile = ProxyProfile(
        id = 31,
        groupId = 1,
        name = "manual",
        beanBlob = KryoSerializer.serialize(testEnterpriseBean()),
        protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
    )
    private val config = EngineConfig.Singbox(
        profile.beanBlob, profile.protocolType, profileId = profile.id, proxyMode = true,
    )

    @Test
    fun `only explicit singbox selection can use a manual endpoint`() = runTest {
        val key = longPreferencesKey("singbox_selected_profile_id")
        every { store.data } returns flowOf(mutablePreferencesOf(key to profile.id))
        coEvery { profiles.getById(profile.id) } returns profile
        coEvery { chains.getAll() } returns emptyList()
        val manual = SettingsModel(manualEngine = EngineId.SINGBOX)
        assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(manual))
        assertNull(engine.buildManualConfigAwaitingStorage(manual.copy(manualEngine = null)))
        assertNull(engine.buildProxyConfigAwaitingStorage(manual.copy(singboxUseByeDpiUpstream = true)))
        every { store.data } returns flowOf(mutablePreferencesOf(key to SingboxEngine.SELECTED_AUTO))
        every { profiles.getAutoCandidatesFlow(any()) } returns flowOf(listOf(profile))
        assertNull(engine.buildProxyConfigAwaitingStorage(manual))
    }

    @Test
    fun `malformed profile and chains never launch a sidecar`() = runTest {
        var launches = 0
        engine.manualSessionFactory = { _, _ ->
            launches++
            error("unexpected session")
        }
        val invalid = listOf(
            config.copy(beanBlob = byteArrayOf(1)),
            config.copy(chainBeanBlobs = listOf(profile.beanBlob)),
            config.copy(missingChainProfileIds = setOf(42L)),
            config.copy(autoSelectBeanBlobs = listOf(profile.beanBlob)),
            config.copy(profileId = null),
            config.copy(routingConfigJson = "{}"),
        )
        for (request in invalid) assertIs<StartResult.Failure>(engine.start(request, Upstream.None))
        assertIs<StartResult.Failure>(engine.start(config, Upstream.Socks5("127.0.0.1", 1080)))
        assertEquals(0, launches)
    }

    @Test
    fun `cancellation releases the session even before libbox gets its config`() = runTest {
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } throws CancellationException()
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        assertFailsWith<CancellationException> { engine.start(config, Upstream.None) }
        engine.stop()
        coVerify(exactly = 1) { session.stop() }
    }

    @Test
    fun `old stored bean without selected id cannot activate a manual endpoint`() = runTest {
        val saved = byteArrayPreferencesKey("singbox_vless_bean")
        every { store.data } returns flowOf(mutablePreferencesOf(saved to profile.beanBlob))
        coEvery { chains.getAll() } returns emptyList()
        assertNull(engine.buildManualConfigAwaitingStorage(SettingsModel(manualEngine = EngineId.SINGBOX)))
    }

    @Test
    fun `unconfirmed process stop blocks the next launch until explicit retry`() = runTest {
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } throws IllegalStateException()
        var stops = 0
        coEvery { session.stop() } coAnswers {
            stops++
            check(stops > 1)
        }
        engine.manualSessionFactory = { _, _ -> session }
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertFalse(engine.isStoppedForRetry())
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        coVerify(exactly = 1) { session.start(any()) }
        engine.stop()
        assertTrue(engine.isStoppedForRetry())
        assertEquals(2, stops)
    }

    @Test
    fun `native failures cannot expose profile values or leave a retry running`() = runTest {
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } throws IllegalStateException("private-password")
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        assertEquals(StartResult.Failure("manual profile startup failed"), engine.start(config, Upstream.None))
        coVerify(exactly = 1) { session.stop() }
    }
}

internal fun testEnterpriseBean(protocolName: String = "ikev2") = EnterpriseVpnBean().apply {
    protocol = protocolName
    serverAddress = "192.0.2.1"
    serverPort = if (protocolName == "ikev2") 500 else 443
    serverName = "vpn.example.org"
    username = "private-user"
    password = "private-password"
}
