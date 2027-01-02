package ru.ozero.app.ui.splittunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SplitTunnelRoutingPolicyTest {
    private val dispatcher = StandardTestDispatcher()
    private val apps = SplitTunnelTestApps(emptyList())
    private val dao = SplitTunnelTestRuleDao()
    private val settings = SplitTunnelTestSettings()
    private val tunnelController = TunnelController()
    private lateinit var viewModel: SplitTunnelViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        viewModel = SplitTunnelViewModel(apps, dao, settings, tunnelController)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun matchingExternalValueCannotAdmitAnotherWriteWhileOriginalSetterIsStillSuspended(writeFails: Boolean) = runTest {
        val requested = RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE)
        val newer = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val gate = CompletableDeferred<Unit>()
        settings.routingGate = gate
        settings.failRoutingWrite = writeFails
        try {
            advanceUntilIdle()
            viewModel.onRoutingConfigChange(requested)
            advanceUntilIdle()
            settings.emitRoutingJson(RoutingConfigCodec.toJson(requested))
            advanceUntilIdle()
            viewModel.onRoutingConfigChange(newer)
            advanceUntilIdle()
            assertTrue(viewModel.routingPolicy.value.saving)
            assertEquals(listOf(RoutingConfigCodec.toJson(requested)), settings.routingWrites.toList())
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(requested, viewModel.routingPolicy.value.config)
            assertEquals(writeFails, viewModel.routingPolicy.value.error != null)
            val settled = requireNotNull(viewModel.routingPolicy.value.lastWrite)
            assertEquals(viewModel.routingPolicy.value.writeAttempt, settled.attempt)
            assertEquals(writeFails, settled.error != null)
            settings.emitRoutingJson(RoutingConfigCodec.toJson(newer))
            advanceUntilIdle()
            assertEquals(newer, viewModel.routingPolicy.value.config)
            assertEquals(settled, viewModel.routingPolicy.value.lastWrite)
            assertEquals(null, viewModel.routingPolicy.value.error)
            assertFalse(viewModel.routingPolicy.value.saving)
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun `routing changes persist DNS and reset to the engine default`() = runTest {
        advanceUntilIdle()
        val policy = ru.ozero.shared.routingui.RoutingConfig(
            dnsProvider = ru.ozero.shared.routingui.DnsProvider.QUAD9,
        )
        viewModel.onRoutingConfigChange(policy)
        advanceUntilIdle()
        assertEquals(policy, viewModel.routingPolicy.value.config)
        assertFalse(viewModel.routingPolicy.value.saving)
        assertTrue(settings.routingJson != null)

        viewModel.resetRoutingPolicy()
        advanceUntilIdle()
        assertNull(settings.routingJson)
        assertEquals(ru.ozero.shared.routingui.RoutingConfig(), viewModel.routingPolicy.value.config)
    }

    @Test
    fun `routing write failure keeps previous policy and permits retry`() = runTest {
        advanceUntilIdle()
        val before = viewModel.routingPolicy.value.config
        val policy = ru.ozero.shared.routingui.RoutingConfig(
            dnsProvider = ru.ozero.shared.routingui.DnsProvider.GOOGLE,
        )
        settings.failRoutingWrite = true
        viewModel.onRoutingConfigChange(policy)
        advanceUntilIdle()
        assertEquals(before, viewModel.routingPolicy.value.config)
        assertFalse(viewModel.routingPolicy.value.saving)
        assertTrue(viewModel.routingPolicy.value.error != null)
        val firstAttempt = viewModel.routingPolicy.value.writeAttempt
        val firstError = viewModel.routingPolicy.value.error
        viewModel.onRoutingConfigChange(policy)
        advanceUntilIdle()
        assertEquals(firstAttempt + 1, viewModel.routingPolicy.value.writeAttempt)
        assertEquals(firstError, viewModel.routingPolicy.value.error)
        assertEquals(before, viewModel.routingPolicy.value.config)

        settings.failRoutingWrite = false
        viewModel.onRoutingConfigChange(policy)
        advanceUntilIdle()
        assertEquals(policy, viewModel.routingPolicy.value.config)
        assertEquals(firstAttempt + 2, viewModel.routingPolicy.value.writeAttempt)
    }

    @Test
    fun `routing changes are rejected while the tunnel is active`() = runTest {
        advanceUntilIdle()
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        viewModel.onRoutingConfigChange(
            ru.ozero.shared.routingui.RoutingConfig(dnsProvider = ru.ozero.shared.routingui.DnsProvider.GOOGLE),
        )
        advanceUntilIdle()
        assertNull(settings.routingJson)
        assertTrue(viewModel.routingPolicy.value.error != null)
    }

    @Test
    fun `default resets are idempotent and a confirmed import can still repair unreadable rules`() = runTest {
        val draft = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val firstRead = CompletableDeferred<Unit>()
        val repository = settings
        val delayed = object : SettingsRepository by repository {
            override val settings = repository.settings.onStart { firstRead.await() }
        }
        val model = SplitTunnelViewModel(apps, dao, delayed, tunnelController)
        advanceUntilIdle()
        assertFalse(model.routingPolicy.value.loaded)
        model.resetRoutingPolicy()
        model.onRoutingConfigChange(draft)
        assertTrue(settings.routingWrites.isEmpty())
        firstRead.complete(Unit)
        advanceUntilIdle()
        val initial = model.routingPolicy.value
        assertTrue(initial.loaded)
        assertTrue(settings.routingWrites.isEmpty())

        model.resetRoutingPolicy()
        advanceUntilIdle()
        assertEquals(initial, model.routingPolicy.value)
        settings.emitRoutingJson("{broken")
        advanceUntilIdle()
        val unreadable = model.routingPolicy.value
        assertNull(unreadable.config)
        assertEquals("{broken", settings.routingJson)
        assertTrue(settings.routingWrites.isEmpty())
        model.onRoutingConfigChange(draft)
        advanceUntilIdle()
        assertEquals(draft, model.routingPolicy.value.config)
        model.resetRoutingPolicy()
        advanceUntilIdle()
        assertEquals(RoutingConfig(), model.routingPolicy.value.config)
        assertFalse(model.routingPolicy.value.saving)
        model.resetRoutingPolicy()
        model.onRoutingConfigChange(draft)
        advanceUntilIdle()
        assertEquals(draft, model.routingPolicy.value.config)
        val encoded = RoutingConfigCodec.toJson(draft)
        assertEquals(listOf(encoded, null, encoded), settings.routingWrites)
    }

    @Test
    fun `an unreadable policy can be explicitly reset and edited again`() = runTest {
        settings.emitRoutingJson("{broken")
        advanceUntilIdle()
        assertTrue(viewModel.routingPolicy.value.loaded)
        assertNull(viewModel.routingPolicy.value.config)
        assertTrue(viewModel.routingPolicy.value.error != null)
        assertEquals("{broken", settings.routingJson)
        assertTrue(settings.routingWrites.isEmpty())

        viewModel.resetRoutingPolicy()
        advanceUntilIdle()
        assertNull(settings.routingJson)
        assertEquals(RoutingConfig(), viewModel.routingPolicy.value.config)
        assertNull(viewModel.routingPolicy.value.error)
        assertFalse(viewModel.routingPolicy.value.saving)

        val draft = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        viewModel.onRoutingConfigChange(draft)
        advanceUntilIdle()
        assertEquals(draft, viewModel.routingPolicy.value.config)
        assertEquals(listOf(null, RoutingConfigCodec.toJson(draft)), settings.routingWrites)
    }

    @Test
    fun `a failed reset preserves unreadable rules and can be retried`() = runTest {
        settings.emitRoutingJson("{broken")
        advanceUntilIdle()
        settings.failRoutingWrite = true
        viewModel.resetRoutingPolicy()
        advanceUntilIdle()
        val failed = viewModel.routingPolicy.value
        assertNull(failed.config)
        assertFalse(failed.saving)
        assertEquals("Не удалось сохранить правила.", failed.error)
        assertEquals("{broken", settings.routingJson)
        assertEquals(listOf<String?>(null), settings.routingWrites)

        settings.failRoutingWrite = false
        viewModel.resetRoutingPolicy()
        advanceUntilIdle()
        assertEquals(RoutingConfig(), viewModel.routingPolicy.value.config)
        assertNull(viewModel.routingPolicy.value.error)
        assertNull(settings.routingJson)
        assertEquals(failed.writeAttempt + 1, viewModel.routingPolicy.value.writeAttempt)
        assertEquals(listOf<String?>(null, null), settings.routingWrites)
    }

    @Test
    fun `an invalid domain pattern leaves the stored policy intact and a corrected group is accepted`() = runTest {
        advanceUntilIdle()
        val existing = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        viewModel.onRoutingConfigChange(existing)
        advanceUntilIdle()
        val saved = checkNotNull(settings.routingJson)
        val attempt = viewModel.routingPolicy.value.writeAttempt
        fun withPattern(pattern: String): RoutingConfig {
            val sources = RoutingGroupSources(domainRegexes = listOf(pattern))
            return existing.copy(groups = listOf(RoutingGroup("news", "News", true, RoutingGroupAction.Block, sources)))
        }
        viewModel.onRoutingConfigChange(withPattern("("))
        advanceUntilIdle()
        val rejected = viewModel.routingPolicy.value
        assertEquals("Проверьте правила маршрутизации.", rejected.error)
        assertFalse(rejected.saving)
        assertEquals(attempt + 1, rejected.writeAttempt)
        assertEquals(existing, rejected.config)
        assertEquals(listOf<String?>(saved), settings.routingWrites.toList())

        val corrected = withPattern("news[0-9]+")
        viewModel.onRoutingConfigChange(corrected)
        advanceUntilIdle()
        assertEquals(corrected, viewModel.routingPolicy.value.config)
        assertNull(viewModel.routingPolicy.value.error)
        assertEquals(listOf<String?>(saved, RoutingConfigCodec.toJson(corrected)), settings.routingWrites.toList())
    }

    @Test
    fun `a stale settings update and second tap cannot replace a policy awaiting persistence`() = runTest {
        advanceUntilIdle()
        val original = RoutingConfig()
        val first = original.copy(dnsProvider = DnsProvider.QUAD9)
        val other = original.copy(dnsProvider = DnsProvider.GOOGLE)
        val gate = CompletableDeferred<Unit>()
        settings.routingGate = gate
        val initialAttempt = viewModel.routingPolicy.value.writeAttempt
        viewModel.onRoutingConfigChange(original)
        assertEquals(initialAttempt, viewModel.routingPolicy.value.writeAttempt)
        viewModel.onRoutingConfigChange(first)
        advanceUntilIdle()
        viewModel.onRoutingConfigChange(other)
        settings.emitRoutingJson(RoutingConfigCodec.toJson(other))
        advanceUntilIdle()
        val waiting = viewModel.routingPolicy.value
        assertTrue(waiting.saving)
        assertEquals(initialAttempt + 1, waiting.writeAttempt)
        assertEquals(original, waiting.config)
        assertEquals(1, settings.routingWrites.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.routingPolicy.value.saving)
        assertEquals(first, viewModel.routingPolicy.value.config)
        viewModel.onRoutingConfigChange(original)
        advanceUntilIdle()
        assertNull(settings.routingJson)
        assertEquals(original, viewModel.routingPolicy.value.config)
        assertEquals(2, settings.routingWrites.size)
        assertEquals(initialAttempt + 2, viewModel.routingPolicy.value.writeAttempt)
    }

    @Test
    fun `starting a tunnel after tapping save but before the write preserves the previous policy`() = runTest {
        advanceUntilIdle()
        val next = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        viewModel.onRoutingConfigChange(next)
        assertTrue(viewModel.routingPolicy.value.saving)
        tunnelController.onProbing(EngineId.BYEDPI)
        advanceUntilIdle()
        val rejected = viewModel.routingPolicy.value
        assertEquals("Остановите VPN для изменения правил.", rejected.error)
        assertEquals(RoutingConfig(), rejected.config)
        assertFalse(rejected.saving)
        assertTrue(settings.routingWrites.isEmpty())
        assertNull(settings.routingJson)
    }
}
