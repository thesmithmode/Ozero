package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.InMemoryFptnConfigStore
import ru.ozero.enginemasterdns.MasterDnsConfigStore
import ru.ozero.enginemasterdns.MasterDnsPersistedConfig
import ru.ozero.enginemasterdns.deploy.MasterDnsDeployState as Step
import ru.ozero.enginemasterdns.deploy.MasterDnsServerDeployer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeploymentAndTokenRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = mockk<MasterDnsConfigStore>(relaxUnitFun = true)
    private val deployer = mockk<MasterDnsServerDeployer>()
    private lateinit var vm: MasterDnsSettingsViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { store.config() } returns flowOf(MasterDnsPersistedConfig(configToml = "previous"))
        vm = MasterDnsSettingsViewModel(store, deployer)
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun inFlightConflictCannotContinueAndNewDeploymentReplacesPendingCredentials() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val conflict = Step.AmneziaDnsConflict("udp", ":53")
        every { deployer.deploy(any()) } returns flow {
            emit(conflict)
            gate.await()
        }
        val continued = mutableListOf<String>()
        every { deployer.removeAmneziaDnsAndContinue(any()) } answers {
            continued += firstArg<ru.ozero.enginemasterdns.deploy.MasterDnsDeployCredentials>().host
            flowOf(Step.Done("replacement"))
        }
        vm.onDeployClick("first.test", 22, "user", charArrayOf('a'))
        advanceUntilIdle()
        vm.onAmneziaDnsRemoveAndContinue()
        advanceUntilIdle()
        assertTrue(continued.isEmpty())
        assertEquals(conflict, vm.state.value.deployState)
        gate.complete(Unit)
        advanceUntilIdle()
        val password = charArrayOf('b')
        vm.onDeployClick("next.test", 2022, "user", password)
        advanceUntilIdle()
        assertEquals('\u0000', password.single())
        vm.onAmneziaDnsRemoveAndContinue()
        advanceUntilIdle()
        vm.onAmneziaDnsRemoveAndContinue()
        advanceUntilIdle()
        assertEquals(listOf("next.test"), continued)
        coVerify(exactly = 1) { store.setServerIp("next.test") }
        coVerify(exactly = 1) { store.setServerPort(2022) }
    }

    @Test
    fun longRemovalHistoryTrimsOldStepsAndFailedRemovalCanBeRetried() = runTest(dispatcher) {
        every { deployer.undeploy(any()) } returns flow {
            emit(Step.Connecting)
            repeat(60) { emit(Step.Error("step-$it")) }
            error("offline")
        }
        vm.onUndeployClick("local.test", 22, "user", charArrayOf('x'))
        advanceUntilIdle()
        val failed = vm.state.value
        assertEquals(Step.Error("unexpected_error"), failed.deployState)
        assertEquals(50, failed.deployLog.size)
        assertTrue(failed.deployLog.first().endsWith("step-11"))
        assertTrue(failed.deployLog.last().endsWith("offline"))
        coVerify(exactly = 0) { store.setEnabled(any()) }
        every { deployer.undeploy(any()) } returns flowOf(Step.Idle, Step.Removing, Step.Removed)
        coEvery { store.setServerIp("") } throws IllegalStateException("disk full")
        vm.onUndeployClick("local.test", 22, "user", charArrayOf('x'))
        advanceUntilIdle()
        assertEquals(Step.Removed, vm.state.value.deployState)
        assertEquals(3, vm.state.value.deployLog.size)
        coVerify(exactly = 1) { store.setEnabled(false) }
        coVerify(exactly = 0) { store.setServerPort(any()) }
    }

    @Test
    fun rejectedEditsAndFailedDeployPersistenceDoNotActivateIncompleteConfig() = runTest(dispatcher) {
        coEvery { store.setConfigToml(any()) } throws IllegalStateException("read only")
        coEvery { store.setResolvers(any()) } throws IllegalStateException("read only")
        vm.onConfigTomlChange("edit")
        vm.onResolversChange(" a \n \n b ")
        advanceUntilIdle()
        coVerify { store.setResolvers(listOf("a", "b")) }
        every { deployer.deploy(any()) } returns flowOf(Step.Idle, Step.Done("new"))
        vm.onDeployClick("local.test", 22, "user", charArrayOf('x'))
        advanceUntilIdle()
        assertEquals("previous", vm.state.value.configToml)
        coVerify { store.setConfigToml("edit") }
        coVerify { store.setConfigToml("new") }
        coVerify(exactly = 0) { store.setEnabled(true) }
        coEvery { store.setConfigToml(any()) } returns Unit
        vm.onDeployReset()
        vm.onDeployClick("local.test", 22, "user", charArrayOf('y'))
        advanceUntilIdle()
        coVerify { store.setServerIp("local.test") }
        coVerify(exactly = 0) { store.setEnabled(true) }
        assertFalse(vm.state.value.deployLog.any { "read only" in it })
    }

    @Test
    fun blankTokenClearsStaleServerForBothInconsistentSelectionModes() = runTest(dispatcher) {
        for (auto in listOf(false, true)) {
            val config = FptnConfig(token = "old", autoSelect = auto, selectedServerName = if (auto) "old" else null)
            val memory = InMemoryFptnConfigStore(config)
            val model = FptnEngineSettingsViewModel(memory)
            try {
                model.onTokenSave("   ")
                assertTrue(memory.snapshot.autoSelect)
                assertNull(memory.snapshot.selectedServerName)
                assertEquals(config.copy(token = "", autoSelect = true, selectedServerName = null), memory.snapshot)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }
}
