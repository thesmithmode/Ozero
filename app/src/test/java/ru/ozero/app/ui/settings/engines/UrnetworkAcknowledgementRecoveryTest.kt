package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import java.io.IOException
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkAcknowledgementRecoveryTest : UrnetworkLocationsViewModelFixture() {
    enum class AcknowledgementFailure { READ, CANCELLED, STALE }

    @ParameterizedTest
    @EnumSource(AcknowledgementFailure::class)
    fun `uncertain acknowledgement preserves committed detail and never writes an unconfirmed mirror`(
        failure: AcknowledgementFailure,
    ) = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val initial = UrnetworkConfig(
            selectedLocation = UrnetworkLocationSelection("DE", null, null),
            cachedCountries = listOf(germany, norway, sweden),
        )
        val backing = InMemoryUrnetworkConfigStore(initial)
        var failNextRead = false
        val store = object : UrnetworkConfigStore by backing {
            override fun config(): Flow<UrnetworkConfig> {
                if (!failNextRead) return backing.config()
                failNextRead = false
                return when (failure) {
                    AcknowledgementFailure.READ -> flow { throw IOException("fixture unavailable snapshot") }
                    AcknowledgementFailure.CANCELLED -> flow {
                        throw CancellationException("fixture cancelled snapshot")
                    }
                    AcknowledgementFailure.STALE -> flowOf(initial)
                }
            }

            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                val before = backing.config().first()
                backing.update(transform)
                if (before.selectedLocation.countryCode == "DE" &&
                    backing.config().first().selectedLocation.countryCode == "NO"
                ) {
                    failNextRead = true
                }
            }
        }
        val settings = FakeSettingsRepo()
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, store, idleTunnel())
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            advanceUntilIdle()
            assertEquals("NO", backing.config().first().selectedLocation.countryCode)
            assertEquals("NO", awaitReadyState(model).selectedLocation?.countryCode)
            assertEquals(emptyList<String?>(), settings.countryCodeUpdates)

            model.selectLocation(FakeLocationToken("SE"))
            advanceUntilIdle()
            assertEquals("SE", backing.config().first().selectedLocation.countryCode)
            assertEquals(listOf<String?>("SE"), settings.countryCodeUpdates)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `cancelled compatibility write keeps authoritative detail and releases the next selection`() = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val sweden = UrnetworkCachedLocation("Sweden", "SE")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway, sweden),
            ),
        )
        val persisted = mutableListOf<String>()
        val settings = object : SettingsRepository by FakeSettingsRepo() {
            override suspend fun setUrnetworkCountryCodeIfCurrent(code: String, isCurrent: () -> Boolean) {
                if (code == "NO") throw CancellationException("fixture cancelled mirror")
                if (isCurrent()) persisted += code
            }
        }
        val model = UrnetworkLocationsViewModel(FakeUrnetworkBridge(), settings, backing, idleTunnel())
        try {
            assertEquals(germany, awaitReadyState(model).selectedLocation)
            model.selectLocation(FakeLocationToken("NO"))
            advanceUntilIdle()
            assertEquals("NO", backing.config().first().selectedLocation.countryCode)
            assertEquals("NO", awaitReadyState(model).selectedLocation?.countryCode)
            assertEquals(emptyList<String>(), persisted)

            model.selectLocation(FakeLocationToken("SE"))
            advanceUntilIdle()
            assertEquals("SE", backing.config().first().selectedLocation.countryCode)
            assertEquals(listOf("SE"), persisted)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed preference write cannot undo a running bridge choice`(active: Boolean) = runTest {
        val germany = UrnetworkCachedLocation("Germany", "DE")
        val norway = UrnetworkCachedLocation("Norway", "NO")
        val backing = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                selectedLocation = UrnetworkLocationSelection("DE", null, null),
                cachedCountries = listOf(germany, norway),
            ),
        )
        var fail = true
        val store = object : UrnetworkConfigStore by backing {
            override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                val next = transform(backing.config().first())
                if (fail && next.selectedLocation.countryCode == "NO") throw IOException("fixture write failed")
                backing.update(transform)
            }
        }
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = germany)
        val settings = FakeSettingsRepo()
        val model = UrnetworkLocationsViewModel(bridge, settings, store, if (active) activeTunnel() else idleTunnel())
        try {
            assertEquals("DE", awaitReadyState(model).selectedLocation?.countryCode)
            model.selectLocation(FakeLocationToken("NO"))
            advanceUntilIdle()
            assertEquals("NO", bridge.lastPreferredLocation?.countryCode)
            assertEquals("DE", backing.config().first().selectedLocation.countryCode)
            assertEquals("NO", awaitReadyState(model).selectedLocation?.countryCode)
            assertEquals(emptyList<String?>(), settings.countryCodeUpdates)

            fail = false
            model.selectLocation(FakeLocationToken("NO"))
            advanceUntilIdle()
            assertEquals("NO", backing.config().first().selectedLocation.countryCode)
            assertEquals(listOf<String?>("NO"), settings.countryCodeUpdates)
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
