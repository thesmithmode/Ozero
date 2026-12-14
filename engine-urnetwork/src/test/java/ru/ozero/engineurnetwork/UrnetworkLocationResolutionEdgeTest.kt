package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationList
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.FilteredLocations
import com.bringyour.sdk.LocationsViewController
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkLocationResolutionEdgeTest {
    private val request = UrnetworkLocationSelection("fr", "Occitanie", "Toulouse")
    private val controller = ConnectViewController()
    private val locations = spyk(LocationsViewController())
    private val device = DeviceLocal(openLocations = { locations })

    private fun resolve(block: TestScope.(UrnetworkPreferredLocationConnector) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block(UrnetworkPreferredLocationConnector(this))
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun location(code: String, label: String) = ConnectLocation().apply {
        countryCode = code
        name = label
    }

    private fun entries(vararg values: ConnectLocation?) = object : ConnectLocationList() {
        override fun len() = values.size.toLong()
        override fun get(index: Long) = values[index.toInt()]
    }

    private fun results(
        towns: ConnectLocationList? = null,
        areas: ConnectLocationList? = null,
        nations: ConnectLocationList? = null,
    ) = object : FilteredLocations() {
        override val cities = towns
        override val regions = areas
        override val countries = nations
    }

    @Test
    fun `partial updates skip broken and foreign rows and select the first valid region`() = resolve { connector ->
        val noCode = object : ConnectLocation() {
            override var countryCode: String
                get() = error("removed")
                set(value) {
                    super.countryCode = value
                }
        }
        val noName = object : ConnectLocation() {
            override var name: String
                get() = error("removed")
                set(value) {
                    super.name = value
                }
        }.apply { countryCode = "fr" }
        val city = entries(null, noName, noCode, location("BE", "Toulouse"), location("FR", "Nice"))
        val region = location("Fr", "occitanie")
        val country = location("FR", "France")
        val invalid = entries(null, noCode, location("BE", "Belgium"))
        connector.connect(request, device, controller)
        val listener = locations.listener
        listener.filteredLocationsChanged(results(), "")
        listener.filteredLocationsChanged(results(city, entries(), invalid), "")
        assertNull(controller.requested)
        val regions = entries(null, noName, noCode, location("BE", "Occitanie"), location("FR", "Centre"), region)
        listener.filteredLocationsChanged(results(city, regions, entries(country)), "")
        assertSame(region, controller.requested)
        assertEquals(1, locations.closed)
        testScheduler.advanceUntilIdle()
        assertEquals(0, controller.bestAttempts)
    }

    @Test
    fun `unavailable city and region lists still allow a country match on a later update`() = resolve { connector ->
        val france = location("fr", "France")
        connector.connect(request, device, controller)
        locations.listener.filteredLocationsChanged(results(entries(), entries(), entries()), "")
        assertNull(controller.requested)
        val list = entries(null, location("BE", "Belgium"), france)
        locations.listener.filteredLocationsChanged(results(nations = list), "")
        assertSame(france, controller.requested)
        assertEquals(1, locations.stopped)
        assertEquals(1, locations.closed)
    }

    @Test
    fun `synchronous match followed by filter failure cannot trigger a second connection`() = resolve { connector ->
        val city = location("FR", "Toulouse")
        every { locations.filterLocations("") } answers {
            locations.listener.filteredLocationsChanged(results(towns = entries(city)), "")
            error("filter closed after reply")
        }
        connector.connect(request, device, controller)
        testScheduler.advanceUntilIdle()
        assertSame(city, controller.requested)
        assertEquals(0, controller.bestAttempts)
        assertEquals(1, locations.stopped)
        assertEquals(1, locations.closed)
    }

    @Test
    fun `blank locality skips damaged city and region lists and timeout permits retry`() = resolve { connector ->
        connector.connect(request.copy(city = " ", region = " "), device, controller)
        locations.listener.filteredLocationsChanged(results(entries(), entries(), null), "")
        testScheduler.advanceUntilIdle()
        assertEquals(1, controller.bestAttempts)
        connector.connect(request.copy(city = null, region = null), device, controller)
        val france = location("FR", "France")
        locations.listener.filteredLocationsChanged(results(nations = entries(france)), "")
        assertSame(france, controller.requested)
        assertEquals(2, locations.closed)
    }
}
