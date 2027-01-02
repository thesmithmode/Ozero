package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineurnetwork.EngineUrnetwork
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.withUrnetworkLocationWrite
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkSelectionPersistenceTest : UrnetworkLocationsViewModelFixture() {
    @Test
    fun `failed offline concrete location write restores the confirmed country`() = runTest {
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
                throw IOException("fixture write failure")
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            val selected = FakeLocationToken("NO")
            model.selectLocation(selected)
            runCurrent()
            assertEquals(selected, awaitReadyState(model).selectedLocation)
            releaseWrite.complete(Unit)
            advanceUntilIdle()
            assertEquals(germany, awaitReadyState(model).selectedLocation)
        } finally {
            releaseWrite.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed earlier concrete write cannot replace a newer pending concrete choice`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway, sweden),
            ),
        )
        val releaseOlder = CompletableDeferred<Unit>()
        val releaseLatest = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                if (transform(backing.config().first()).selectedLocation.countryCode == "NO") {
                    releaseOlder.await()
                    throw IOException("fixture earlier write failure")
                }
                releaseLatest.await()
                backing.update(transform)
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            runCurrent()
            val latest = FakeLocationToken("SE")
            model.selectLocation(latest)
            runCurrent()
            releaseOlder.complete(Unit)
            runCurrent()
            assertEquals(latest, awaitReadyState(model).selectedLocation)
            releaseLatest.complete(Unit)
            advanceUntilIdle()
            assertEquals(latest, awaitReadyState(model).selectedLocation)
            assertEquals("SE", backing.config().first().selectedLocation.countryCode)
        } finally {
            releaseOlder.complete(Unit)
            releaseLatest.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed concrete write does not overwrite an externally restored selection`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway, sweden),
            ),
        )
        val release = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                release.await()
                throw IOException("fixture write failure")
            }
        }
        val model = vm(store = delayed)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            runCurrent()
            backing.update { it.copy(selectedLocation = UrnetworkLocationSelection("SE", null, null)) }
            runCurrent()
            assertEquals(sweden, awaitReadyState(model).selectedLocation)
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(sweden, awaitReadyState(model).selectedLocation)
        } finally {
            release.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `failed concrete write with no detail does not replace the previous engine country fallback`() = runTest {
        for (previous in listOf<String?>(null, "DE")) {
            val norway = UrnetworkCachedLocation("Norway", "NO")
            val backing = InMemoryUrnetworkConfigStore(UrnetworkConfig(cachedCountries = listOf(norway)))
            val failedStore = object : UrnetworkConfigStore by backing {
                override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                    throw IOException("fixture detail write failed")
                }
            }
            val settings = RecordingCountryMirror(previous)
            val bridge = FakeUrnetworkBridge()
            val model = UrnetworkLocationsViewModel(bridge, settings, failedStore, idleTunnel())
            try {
                assertNull(awaitReadyState(model).selectedLocation)
                model.selectLocation(FakeLocationToken("NO"))
                advanceUntilIdle()
                assertNull(awaitReadyState(model).selectedLocation)
                assertNull(backing.config().first().selectedLocation.normalized())
                val engine = EngineUrnetwork(backing, bridge, mockk(), backgroundScope)
                val config = engine.buildManualConfig(settings.settings.first()) as EngineConfig.Urnetwork
                assertEquals(previous, config.region)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun `failed fallback clear preserves the confirmed detailed selection`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany),
            ),
        )
        val settings = RecordingCountryMirror("DE") { throw IOException("fixture fallback write failed") }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, store, idleTunnel())
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(null)
            advanceUntilIdle()
            assertEquals("DE", store.config().first().selectedLocation.countryCode)
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            assertEquals("DE", settings.settings.first().urnetworkCountryCode)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `concrete detail stays authoritative when updating the legacy mirror fails`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
            ),
        )
        val settings = RecordingCountryMirror("DE") { throw IOException("fixture fallback write failed") }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, store, idleTunnel())
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            val choice = FakeLocationToken("NO")
            model.selectLocation(choice)
            advanceUntilIdle()
            assertEquals("NO", store.config().first().selectedLocation.countryCode)
            assertEquals(choice, awaitReadyState(model).selectedLocation)
            assertEquals("DE", settings.settings.first().urnetworkCountryCode)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `newer Automatic persists after an earlier country mirror write settles`() = runTest {
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(cachedCountries = listOf(norway)))
        val enteredMirror = CompletableDeferred<Unit>()
        val releaseMirror = CompletableDeferred<Unit>()
        val settings = RecordingCountryMirror { country ->
            if (country == "NO") {
                enteredMirror.complete(Unit)
                releaseMirror.await()
            }
        }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, store, idleTunnel())
        try {
            assertNull(awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            enteredMirror.await()
            model.selectLocation(null)
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseMirror.complete(Unit)
            advanceUntilIdle()
            assertNull(store.config().first().selectedLocation.normalized())
            assertNull(settings.settings.first().urnetworkCountryCode)
            assertNull(awaitReadyState(model).selectedLocation)
        } finally {
            releaseMirror.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `older detail confirmation cannot replace a newer pending Automatic choice`() = runTest {
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val backing = InMemoryUrnetworkConfigStore(UrnetworkConfig(cachedCountries = listOf(norway)))
        val releaseDetail = CompletableDeferred<Unit>()
        val enteredDetail = CompletableDeferred<Unit>()
        val delayed = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                if (transform(backing.config().first()).selectedLocation.countryCode == "NO") {
                    enteredDetail.complete(Unit)
                    releaseDetail.await()
                }
                backing.update(transform)
            }
        }
        val enteredClear = CompletableDeferred<Unit>()
        val releaseClear = CompletableDeferred<Unit>()
        val settings = RecordingCountryMirror { country ->
            if (country == null) {
                enteredClear.complete(Unit)
                releaseClear.await()
            }
        }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, delayed, idleTunnel())
        try {
            assertNull(awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            enteredDetail.await()
            model.selectLocation(null)
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseDetail.complete(Unit)
            enteredClear.await()
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseClear.complete(Unit)
            advanceUntilIdle()
            assertNull(awaitReadyState(model).selectedLocation)
            assertNull(backing.config().first().selectedLocation.normalized())
            assertNull(settings.settings.first().urnetworkCountryCode)
        } finally {
            releaseDetail.complete(Unit)
            releaseClear.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `coalesced local observations cannot hide a later external selection`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway, sweden),
            ),
        )
        val resumeObservations = CompletableDeferred<Unit>()
        val releaseFailure = CompletableDeferred<Unit>()
        var firstObserver = true
        val coalesced = object : UrnetworkConfigStore by backing {
            override fun config(): Flow<UrnetworkConfig> {
                val uiObserver = firstObserver
                firstObserver = false
                return flow {
                    // Bind the pause to the initial UI observation, not a later short-lived reader.
                    if (uiObserver) {
                        emit(backing.config().first())
                        resumeObservations.await()
                    }
                    emitAll(backing.config())
                }
            }

            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                if (transform(backing.config().first()).selectedLocation.countryCode == "SE") {
                    releaseFailure.await()
                    throw IOException("fixture latest write failure")
                }
                backing.update(transform)
            }
        }
        val model = vm(store = coalesced)
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            advanceUntilIdle()
            assertEquals("NO", backing.config().first().selectedLocation.countryCode)
            model.selectLocation(FakeLocationToken("DE"))
            advanceUntilIdle()
            assertEquals("DE", backing.config().first().selectedLocation.countryCode)
            resumeObservations.complete(Unit)
            runCurrent()

            model.selectLocation(FakeLocationToken("SE"))
            runCurrent()
            backing.update { it.copy(selectedLocation = UrnetworkLocationSelection("NO", null, null)) }
            runCurrent()
            assertEquals(norway, awaitReadyState(model).selectedLocation)
            releaseFailure.complete(Unit)
            advanceUntilIdle()
            assertEquals(norway, awaitReadyState(model).selectedLocation)
        } finally {
            resumeObservations.complete(Unit)
            releaseFailure.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `acknowledgement snapshot cannot supersede a newer external observation`(clear: Boolean) = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway, sweden),
            ),
        )
        val snapshotTaken = CompletableDeferred<Unit>()
        val resumeSnapshot = CompletableDeferred<Unit>()
        var pauseNextRead = false
        val delayed = object : UrnetworkConfigStore by backing {
            override fun config(): Flow<UrnetworkConfig> {
                if (!pauseNextRead) return backing.config()
                pauseNextRead = false
                return flow {
                    val captured = backing.config().first()
                    snapshotTaken.complete(Unit)
                    resumeSnapshot.await()
                    emit(captured)
                }
            }

            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                backing.update(transform)
                pauseNextRead = true
            }
        }
        val settings = RecordingCountryMirror("DE")
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, delayed, idleTunnel())
        val restored = if (clear) null else "SE"
        val restoredLocation = if (clear) null else sweden
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            advanceUntilIdle()
            model.selectLocation(FakeLocationToken("NO"))
            snapshotTaken.await()
            backing.update { it.copy(selectedLocation = UrnetworkLocationSelection(restored, null, null)) }
            settings.setUrnetworkCountryCode(restored)
            runCurrent()
            assertEquals(restoredLocation, awaitReadyState(model).selectedLocation)
            resumeSnapshot.complete(Unit)
            advanceUntilIdle()
            assertEquals(restoredLocation, awaitReadyState(model).selectedLocation)
            assertEquals(restored, backing.config().first().selectedLocation.countryCode)
            assertEquals(restored, settings.settings.first().urnetworkCountryCode)
        } finally {
            resumeSnapshot.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `suspended concrete mirror cannot overwrite externally cleared detail and mirror`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
            ),
        )
        val mirrorEntered = CompletableDeferred<Unit>()
        val releaseMirror = CompletableDeferred<Unit>()
        val settings = RecordingCountryMirror("DE") { code ->
            if (code == "NO") {
                mirrorEntered.complete(Unit)
                releaseMirror.await()
            }
        }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, backing, idleTunnel())
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            mirrorEntered.await()
            backing.update { it.copy(selectedLocation = UrnetworkLocationSelection.EMPTY) }
            settings.setUrnetworkCountryCode(null)
            runCurrent()
            assertNull(awaitReadyState(model).selectedLocation)
            releaseMirror.complete(Unit)
            advanceUntilIdle()
            assertNull(awaitReadyState(model).selectedLocation)
            assertNull(backing.config().first().selectedLocation.normalized())
            assertNull(settings.settings.first().urnetworkCountryCode)
        } finally {
            releaseMirror.complete(Unit)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `superseded local selection waiting for the shared write lock never persists`() = runTest {
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(cachedCountries = listOf(norway, sweden)))
        val writes = mutableListOf<String?>()
        val settings = RecordingCountryMirror { writes += it }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, store, idleTunnel())
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            withUrnetworkLocationWrite {
                held.complete(Unit)
                release.await()
            }
        }
        try {
            held.await()
            assertNull(awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            runCurrent()
            model.selectLocation(FakeLocationToken("SE"))
            runCurrent()
            assertNull(store.config().first().selectedLocation.normalized())
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf<String?>("SE"), writes)
            assertEquals("SE", store.config().first().selectedLocation.countryCode)
            assertEquals("SE", settings.settings.first().urnetworkCountryCode)
        } finally {
            release.complete(Unit)
            holder.cancel()
            model.viewModelScope.cancel()
        }
    }

    private class RecordingCountryMirror(
        initial: String? = null,
        private val beforeSave: suspend (String?) -> Unit = {},
    ) : SettingsRepository by FakeSettingsRepo() {
        override val settings = MutableStateFlow(SettingsModel.DEFAULT.copy(urnetworkCountryCode = initial))

        override suspend fun setUrnetworkCountryCode(code: String?) {
            beforeSave(code)
            settings.value = settings.value.copy(urnetworkCountryCode = code)
        }

        override suspend fun setUrnetworkCountryCodeIfCurrent(code: String, isCurrent: () -> Boolean) {
            beforeSave(code)
            if (isCurrent()) settings.value = settings.value.copy(urnetworkCountryCode = code)
        }
    }
}
