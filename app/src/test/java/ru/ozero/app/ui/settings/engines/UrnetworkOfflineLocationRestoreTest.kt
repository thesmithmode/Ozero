package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkOfflineLocationRestoreTest : UrnetworkLocationsViewModelFixture() {
    @Test
    fun `offline selection follows an external saved restore and clear`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val unclassified = UrnetworkCachedLocation("Unknown", null)
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
                cachedBestMatches = listOf(unclassified),
            ),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = false)
        val model = vm(bridge = bridge, store = store)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            store.update { it.copy(selectedLocation = UrnetworkLocationSelection("NO", null, null)) }
            advanceUntilIdle()
            assertEquals(norway, awaitReadyState(model).selectedLocation)

            store.update { it.copy(selectedLocation = UrnetworkLocationSelection.EMPTY) }
            advanceUntilIdle()
            assertNull(awaitReadyState(model).selectedLocation)
            assertEquals(0, bridge.connectPreferredLocationCallCount.get())
            assertEquals(0, bridge.connectToCallCount.get())
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `offline saved location also updates before the catalog has loaded`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(selectedLocation = UrnetworkLocationSelection("DE", null, null)),
        )
        val model = vm(bridge = FakeUrnetworkBridge(deviceAvailable = true), store = store)
        try {
            assertEquals("DE", awaitReadyState(model).selectedLocation?.countryCode)
            store.update { it.copy(selectedLocation = UrnetworkLocationSelection("NO", null, null)) }
            advanceUntilIdle()
            assertEquals("NO", awaitReadyState(model).selectedLocation?.countryCode)
            assertEquals(emptyList(), awaitReadyState(model).countries)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `unrelated cache refresh does not undo a local selection awaiting persistence`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
            ),
        )
        val releaseWrite = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                releaseWrite.await()
                backing.update(transform)
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals("DE", awaitReadyState(model).selectedLocation?.countryCode)
            val selected = FakeLocationToken("NO")
            model.selectLocation(selected)
            runCurrent()
            backing.update { it.copy(cachedCountries = listOf(germany.copy(providerCount = 7), norway)) }
            runCurrent()
            assertEquals(selected, awaitReadyState(model).selectedLocation)
            releaseWrite.complete(Unit)
            advanceUntilIdle()
            assertEquals(selected, awaitReadyState(model).selectedLocation)
        } finally {
            releaseWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `cache refresh does not resurrect the country while a local automatic selection is being saved`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany),
            ),
        )
        val releaseWrite = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                releaseWrite.await()
                backing.update(transform)
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(null)
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            backing.update { it.copy(cachedCountries = listOf(germany.copy(providerCount = 7))) }
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseWrite.complete(Unit)
            advanceUntilIdle()
            assertNull(awaitReadyState(model).selectedLocation)
        } finally {
            releaseWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed automatic selection write releases its pending state`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany),
            ),
        )
        val releaseWrite = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                releaseWrite.await()
                throw IOException("fixture write failure")
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(null)
            runCurrent()
            backing.update { it.copy(cachedCountries = listOf(germany.copy(providerCount = 7))) }
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseWrite.complete(Unit)
            advanceUntilIdle()
            assertEquals("DE", awaitReadyState(model).selectedLocation?.countryCode)
            backing.update { it.copy(cachedCountries = listOf(germany.copy(providerCount = 8))) }
            advanceUntilIdle()
            assertEquals("DE", awaitReadyState(model).selectedLocation?.countryCode)
        } finally {
            releaseWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed earlier automatic write cannot overwrite a subsequently chosen location`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
            ),
        )
        val releaseOldWrite = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                if (transform(backing.config().first()).selectedLocation.normalized() == null) {
                    releaseOldWrite.await()
                    throw IOException("fixture earlier write failure")
                }
                backing.update(transform)
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(null)
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)

            val latest = FakeLocationToken("NO")
            model.selectLocation(latest)
            runCurrent()
            assertEquals(latest, awaitReadyState(model).selectedLocation)
            releaseOldWrite.complete(Unit)
            advanceUntilIdle()
            assertEquals(latest, awaitReadyState(model).selectedLocation)
            assertEquals("NO", backing.config().first().selectedLocation.countryCode)
        } finally {
            releaseOldWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed offline clear does not overwrite selection after the engine starts`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany),
            ),
        )
        val releaseWrite = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                releaseWrite.await()
                throw IOException("fixture write failure")
            }
        }
        var running = false
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun isRunning() = running
            override fun isDeviceAvailable() = running
            override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? =
                if (running) FakeLocationToken("SE") else null
        }
        val tunnel = idleTunnel()
        val model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), delayed, tunnel)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(null)
            runCurrent()
            running = true
            tunnel.onProbing()
            tunnel.onConnecting(EngineId.URNETWORK)
            tunnel.onEngineStarted(EngineId.URNETWORK, 1080)
            runCurrent()
            assertTrue(model.isUrnetworkActive.value)
            val current = awaitReadyState(model).selectedLocation
            releaseWrite.complete(Unit)
            runCurrent()
            assertEquals(current, awaitReadyState(model).selectedLocation)
        } finally {
            releaseWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }
}
