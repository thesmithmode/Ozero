package ru.ozero.app.ui.settings.engines

import android.util.Base64
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginefptn.InMemoryFptnConfigStore
import ru.ozero.enginescore.PersistentLoggers
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FptnEngineSettingsViewModelTest {
    @Test
    fun `experimental form is committed in one update`() = runTest {
        val backing = InMemoryFptnConfigStore()
        val snapshots = mutableListOf<FptnConfig>()
        val store = object : FptnConfigStore by backing {
            override suspend fun update(transform: (FptnConfig) -> FptnConfig) {
                backing.update(transform)
                snapshots += backing.snapshot
            }
        }
        val viewModel = FptnEngineSettingsViewModel(store)
        viewModel.onExperimentalSave(false, true, 12, 7, false)
        advanceUntilIdle()
        assertEquals(1, snapshots.size)
        assertEquals(
            FptnConfig(
                reconnectOnNetworkChange = false, reconnectOnIpChange = true,
                maxReconnectAttempts = 12, reconnectPauseSeconds = 7, resetServerOnDisconnect = false,
            ),
            snapshots.single(),
        )
    }

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(Base64::class)
        every { Base64.decode(any<String>(), any<Int>()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>().trim())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Base64::class)
        Dispatchers.resetMain()
    }

    @Test
    fun `uiState maps valid token and config fields`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(
                token = validToken(),
                selectedServerName = "Exit B",
                bypassMethod = FptnBypassMethod.SNI.strategyName,
                sniDomain = "front.example",
                autoSelect = false,
                reconnectOnNetworkChange = false,
                reconnectOnIpChange = true,
                maxReconnectAttempts = 9,
                reconnectPauseSeconds = 4,
                resetServerOnDisconnect = false,
            ),
        )
        val viewModel = FptnEngineSettingsViewModel(store)
        collectState(viewModel)

        val state = viewModel.uiState.value

        assertEquals(store.snapshot.token, state.savedToken)
        assertEquals("Exit B", state.selectedServerName)
        assertFalse(state.autoSelect)
        assertEquals(FptnBypassMethod.SNI, state.bypassMethod)
        assertEquals("front.example", state.sniDomain)
        assertFalse(state.reconnectOnNetworkChange)
        assertTrue(state.reconnectOnIpChange)
        assertEquals(9, state.maxReconnectAttempts)
        assertEquals(4, state.reconnectPauseSeconds)
        assertFalse(state.resetServerOnDisconnect)
    }

    @Test
    fun `uiState marks invalid non-empty token and defaults unknown bypass`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(
                token = "bad-token",
                bypassMethod = "unknown",
            ),
        )
        val viewModel = FptnEngineSettingsViewModel(store)
        collectState(viewModel)

        val state = viewModel.uiState.value

        assertEquals("bad-token", state.savedToken)
        assertTrue(state.tokenInvalid)
        assertFalse(state.hasToken)
        assertTrue(state.servers.isEmpty())
        assertEquals(FptnBypassMethod.DEFAULT, state.bypassMethod)
    }

    @Test
    fun `onTokenSave preserves manual server when it remains in token`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(
                token = "old",
                selectedServerName = "Exit A",
                autoSelect = false,
            ),
        )
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onTokenSave("  ${validToken()}  ")
        advanceUntilIdle()

        assertEquals(validToken(), store.snapshot.token)
        assertEquals("Exit A", store.snapshot.selectedServerName)
        assertFalse(store.snapshot.autoSelect)
    }

    @Test
    fun `onTokenSave restores auto select when manual server is absent from new token`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(
                token = "old",
                selectedServerName = "Removed exit",
                autoSelect = false,
            ),
        )
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onTokenSave(validToken())
        advanceUntilIdle()

        assertEquals(validToken(), store.snapshot.token)
        assertNull(store.snapshot.selectedServerName)
        assertTrue(store.snapshot.autoSelect)
    }

    @Test
    fun `onTokenSave invalid token cannot retain manual selection`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(
                token = "old",
                selectedServerName = "Exit A",
                autoSelect = false,
            ),
        )
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onTokenSave("  new-token  ")
        advanceUntilIdle()

        assertEquals("new-token", store.snapshot.token)
        assertNull(store.snapshot.selectedServerName)
        assertTrue(store.snapshot.autoSelect)
    }

    @Test
    fun `server selection toggles auto select`() = runTest {
        val store = InMemoryFptnConfigStore(FptnConfig(token = validToken()))
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onServerSelect("Exit A")
        advanceUntilIdle()

        assertEquals("Exit A", store.snapshot.selectedServerName)
        assertFalse(store.snapshot.autoSelect)

        viewModel.onServerSelect(null)
        advanceUntilIdle()

        assertNull(store.snapshot.selectedServerName)
        assertTrue(store.snapshot.autoSelect)
    }

    @Test
    fun `rejected server choice keeps previous state and explicit retry commits`() = runTest {
        val manual = FptnConfig(token = validToken(), selectedServerName = "Exit A", autoSelect = false)
        val automatic = manual.copy(selectedServerName = null, autoSelect = true)
        val backing = InMemoryFptnConfigStore(manual)
        var rejected: Exception? = null
        val store = object : FptnConfigStore by backing {
            override suspend fun update(transform: (FptnConfig) -> FptnConfig) {
                rejected?.let {
                    rejected = null
                    throw it
                }
                backing.update(transform)
            }
        }
        val model = FptnEngineSettingsViewModel(store)
        val attempts = listOf(
            Triple(manual, automatic, IOException()),
            Triple(automatic, manual, IOException()),
            Triple(manual, automatic, CancellationException()),
        )
        mockkObject(PersistentLoggers)
        try {
            every { PersistentLoggers.warn(any(), any(), any()) } returns Unit
            collectState(model)
            for ((before, after, failure) in attempts) {
                fun select() {
                    if (after.autoSelect) model.onAutoSelect() else model.onServerSelect("Exit A")
                }
                rejected = failure
                select()
                advanceUntilIdle()
                assertNull(rejected)
                assertTrue(backing.snapshot == before)
                assertEquals(before.selectedServerName, model.uiState.value.selectedServerName)
                assertEquals(before.autoSelect, model.uiState.value.autoSelect)

                select()
                advanceUntilIdle()
                assertTrue(backing.snapshot == after)
                assertEquals(after.selectedServerName, model.uiState.value.selectedServerName)
                assertEquals(after.autoSelect, model.uiState.value.autoSelect)
            }
            verify(exactly = 2) {
                PersistentLoggers.warn("FptnEngineSettingsViewModel", "settings write failed", null)
            }
        } finally {
            model.viewModelScope.cancel()
            unmockkObject(PersistentLoggers)
        }
    }

    @Test
    fun `stale server selection does not overwrite replacement token`() = runTest {
        val store = InMemoryFptnConfigStore(FptnConfig(token = validToken("Removed exit")))
        val viewModel = FptnEngineSettingsViewModel(store)
        viewModel.onServerSelect("Removed exit")
        store.update { it.copy(token = validToken()) }
        advanceUntilIdle()
        assertEquals(validToken(), store.snapshot.token)
        assertNull(store.snapshot.selectedServerName)
        assertTrue(store.snapshot.autoSelect)
        viewModel.onServerSelect("Exit A")
        advanceUntilIdle()
        assertEquals("Exit A", store.snapshot.selectedServerName)
        assertFalse(store.snapshot.autoSelect)
    }

    @Test
    fun `server tap queued before token removal cannot recreate a manual selection`() = runTest {
        val store = InMemoryFptnConfigStore(FptnConfig(token = validToken()))
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onServerSelect("Exit A")
        store.update { FptnConfig() }
        advanceUntilIdle()

        assertEquals(FptnConfig(), store.snapshot)
    }

    @Test
    fun `onAutoSelect clears selected server and enables auto select`() = runTest {
        val store = InMemoryFptnConfigStore(
            FptnConfig(selectedServerName = "Exit A", autoSelect = false),
        )
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onAutoSelect()
        advanceUntilIdle()

        assertNull(store.snapshot.selectedServerName)
        assertTrue(store.snapshot.autoSelect)
    }

    @Test
    fun `settings mutations update config store`() = runTest {
        val store = InMemoryFptnConfigStore()
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onBypassMethodChange(FptnBypassMethod.OBFUSCATION)
        viewModel.onReconnectNetworkChange(false)
        viewModel.onReconnectIpChange(true)
        viewModel.onMaxAttemptsChange(12)
        viewModel.onPauseSecondsChange(7)
        viewModel.onResetServerChange(false)
        advanceUntilIdle()

        assertEquals(FptnBypassMethod.OBFUSCATION.strategyName, store.snapshot.bypassMethod)
        assertFalse(store.snapshot.reconnectOnNetworkChange)
        assertTrue(store.snapshot.reconnectOnIpChange)
        assertEquals(12, store.snapshot.maxReconnectAttempts)
        assertEquals(7, store.snapshot.reconnectPauseSeconds)
        assertFalse(store.snapshot.resetServerOnDisconnect)
    }

    @Test
    fun `sni domain ignores blank input and trims valid input`() = runTest {
        val store = InMemoryFptnConfigStore(FptnConfig(sniDomain = "old.example"))
        val viewModel = FptnEngineSettingsViewModel(store)

        viewModel.onSniDomainChange("   ")
        advanceUntilIdle()

        assertEquals("old.example", store.snapshot.sniDomain)

        viewModel.onSniDomainChange("  new.example  ")
        advanceUntilIdle()

        assertEquals("new.example", store.snapshot.sniDomain)
    }

    private fun TestScope.collectState(viewModel: FptnEngineSettingsViewModel) {
        backgroundScope.launch {
            viewModel.uiState.collect()
        }
        advanceUntilIdle()
    }

    private fun validToken(firstName: String = "Exit A"): String {
        val json = """{"version":1,"username":"user","password":"pass",
            "servers":[
                {"name":"$firstName","host":"a.example","port":443,"country_code":"nl"},
                {"name":"Exit B","host":"b.example","port":8443,"country_code":"de"}
            ]}"""
        return "fptn:${java.util.Base64.getEncoder().encodeToString(json.toByteArray())}"
    }
}
