package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigDuplicateException
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpGeneratedProfileStorageTest {
    private val config = WarpConfig(
        privateKey = "private",
        publicKey = "public",
        peerPublicKey = "peer",
        peerEndpoint = "192.0.2.1:2408",
        interfaceAddressV4 = "10.0.0.1",
        interfaceAddressV6 = "::/128",
        accountLicense = "license",
    )
    private val slots = MutableStateFlow(emptyList<WarpConfigSlot>())
    private val store = mockk<WarpConfigSlotStore>()
    private lateinit var model: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { store.slots() } returns slots
        coEvery { store.migrateIfNeeded() } returns Unit
        val registrar = object : WarpAutoConfig {
            override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
                onProgress?.invoke("1/1")
                return Result.success(RegisteredWarpConfig(config, "ini"))
            }

            override fun remainingCooldownMs() = 0L
        }
        model = WarpEngineSettingsViewModel(store, registrar, mockk())
    }

    @AfterEach
    fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun storageFailureAfterSuccessfulRegistrationIsVisibleUntilRetryAndDoesNotExposeRawDetails() = runTest {
        coEvery { store.addSlot(any(), config, "ini", any()) } throws IOException("sensitive path")
        model.onGenerate()
        runCurrent()
        val failure = model.uiState.value
        assertFalse(failure.isRegistering)
        assertNull(failure.progressMirror)
        assertNull(failure.errorMessage)
        assertEquals(R.string.warp_save_error_hint, failure.errorMessageRes)
        assertEquals(emptyList(), failure.slots)
        coEvery { store.addSlot(any(), config, "ini", any()) } answers {
            slots.value = listOf(WarpConfigSlot(id = "new", name = firstArg(), config = config, isActive = true))
            "new"
        }
        model.onGenerate()
        assertNull(model.uiState.value.errorMessageRes)
        runCurrent()
        assertEquals("new", model.uiState.value.activeSlotId)
        assertNull(model.uiState.value.errorMessageRes)
        assertNull(model.uiState.value.errorMessage)
        coVerify(exactly = 2) { store.addSlot(any(), config, "ini", any()) }
    }

    @Test
    fun duplicateIsDistinguishedFromFailureToFetchAndDoesNotReplaceActiveSlot() = runTest {
        slots.value = listOf(WarpConfigSlot(id = "first", name = "Main", config = config, isActive = true))
        coEvery { store.addSlot(any(), config, "ini", any()) } throws WarpConfigDuplicateException("first", "Main")
        model.onGenerate()
        runCurrent()
        val state = model.uiState.value
        assertEquals(R.string.warp_duplicate_hint, state.errorMessageRes)
        assertNull(state.errorMessage)
        assertEquals("first", state.activeSlotId)
        assertEquals(1, state.slots.size)
        assertFalse(state.isRegistering)
    }

    @Test
    fun cancelledStorageDoesNotReportAnErrorOrInventAnActiveProfile() = runTest {
        coEvery { store.addSlot(any(), config, "ini", any()) } throws CancellationException()
        model.onGenerate()
        runCurrent()
        val state = model.uiState.value
        assertNull(state.errorMessageRes)
        assertNull(state.errorMessage)
        assertNull(state.activeSlotId)
        assertNull(state.progressMirror)
        assertFalse(state.isRegistering)
    }
}
