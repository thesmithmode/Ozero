package ru.ozero.app.ui.settings.engines

import android.util.Base64
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginefptn.InMemoryFptnConfigStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FptnDeferredSelectionRecoveryTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(Base64::class)
        every { Base64.decode(any<String>(), any<Int>()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>().trim())
        }
    }

    @After
    fun cleanup() {
        unmockkStatic(Base64::class)
        Dispatchers.resetMain()
    }

    @Test
    fun clearingTokenBeforeDeferredSelectionRejectsOldServer() = runTest(dispatcher) {
        val backing = InMemoryFptnConfigStore(FptnConfig(token = token()))
        val release = CompletableDeferred<Unit>()
        var first = true
        val store = object : FptnConfigStore by backing {
            override suspend fun update(transform: (FptnConfig) -> FptnConfig) {
                if (first) {
                    first = false
                    release.await()
                }
                backing.update(transform)
            }
        }
        val model = FptnEngineSettingsViewModel(store)
        model.onServerSelect("Exit A")
        runCurrent()
        model.onTokenSave("")
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals("", backing.snapshot.token)
        assertNull(backing.snapshot.selectedServerName)
        assertTrue(backing.snapshot.autoSelect)
    }

    @Test
    fun failedTokenReplacementLeavesDeferredSelectionUsableAndRetryCanClearIt() = runTest(dispatcher) {
        val original = token()
        val backing = InMemoryFptnConfigStore(FptnConfig(token = original))
        val release = CompletableDeferred<Unit>()
        var first = true
        var reject = false
        val store = object : FptnConfigStore by backing {
            override suspend fun update(transform: (FptnConfig) -> FptnConfig) {
                if (first) {
                    first = false
                    release.await()
                } else if (reject) {
                    throw java.io.IOException("storage unavailable")
                }
                backing.update(transform)
            }
        }
        val model = FptnEngineSettingsViewModel(store)
        model.onServerSelect("Exit A")
        runCurrent()
        reject = true
        assertFailsWith<java.io.IOException> { model.onTokenSave("") }
        assertEquals(original, backing.snapshot.token)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals("Exit A", backing.snapshot.selectedServerName)
        assertFalse(backing.snapshot.autoSelect)
        reject = false
        model.onTokenSave("")
        assertEquals("", backing.snapshot.token)
        assertNull(backing.snapshot.selectedServerName)
        assertTrue(backing.snapshot.autoSelect)
    }

    private fun token(): String {
        val json = """{"version":1,"username":"user","password":"pass",""" +
            """"servers":[{"name":"Exit A","host":"a.example","port":443,"country_code":"nl"}]}"""
        return "fptn:${java.util.Base64.getEncoder().encodeToString(json.toByteArray())}"
    }
}
