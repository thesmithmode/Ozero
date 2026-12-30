package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class SingboxEngineManualBoundaryTest : SingboxEngineSelectionFixture() {
    private val profile = ProxyProfile(
        id = 31,
        groupId = 1,
        name = "manual",
        beanBlob = KryoSerializer.serialize(testEnterpriseBean()),
        protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
    )

    @Test
    fun `manual storage selection rejects missing settings chain and routing policy`() = runTest {
        val prefs = mutablePreferencesOf(selectedProfileKey to profile.id)
        val profiles = mapOf(1L to listOf(profile))
        val settings = SettingsModel(manualEngine = EngineId.SINGBOX)
        val engine = buildEngine(prefs, profiles)
        assertNull(engine.buildManualConfigAwaitingStorage(null))
        assertNull(engine.buildManualConfigAwaitingStorage(settings.copy(routingConfigJson = "{}")))
        val chained = buildEngine(prefs, profiles, chainProfileIds = listOf(42L))
        assertNull(chained.buildManualConfigAwaitingStorage(settings))
        assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(settings))
    }

    @Test
    fun `manual session that is not ready is stopped and never publishes a runtime`() = runTest {
        val engine = buildEngine()
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns false
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        val config = EngineConfig.Singbox(profile.beanBlob, profile.protocolType, profileId = profile.id)

        assertEquals(StartResult.Failure("manual profile startup failed"), engine.start(config, Upstream.None))
        coVerify(exactly = 1) { session.stop() }
        assertEquals(0, engine.getPrivateField("activeSocksPort"))
        assertNull(engine.getPrivateField("pendingConfig"))
    }

    @Test
    fun `failed tun attachment releases a pending manual session`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        engine.setPrivateField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        val config = EngineConfig.Singbox(profile.beanBlob, profile.protocolType, profileId = profile.id)
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        engine.setPrivateField("proxy", null)

        assertIs<TunAttachResult.Failure>(engine.attachTun(0))
        coVerify(exactly = 1) { session.stop() }
        assertNull(engine.getPrivateField("pendingConfig"))
        assertNull(engine.getPrivateField("manualSession"))
    }

    private fun SingboxEngine.setPrivateField(name: String, value: Any?) {
        runtimeStateForTest().let { state ->
            state.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(state, value)
        }
    }

    private fun SingboxEngine.getPrivateField(name: String): Any? =
        runtimeStateForTest().let { state ->
            state.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(state)
        }
}
