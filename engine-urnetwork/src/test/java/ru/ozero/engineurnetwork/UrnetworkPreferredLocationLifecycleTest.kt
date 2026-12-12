package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationList
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.FilteredLocations
import com.bringyour.sdk.LocationsViewController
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
class UrnetworkPreferredLocationLifecycleTest {
    private val selection = UrnetworkLocationSelection("FR", null, "Paris")
    private val paris = ConnectLocation().apply {
        countryCode = "fr"
        name = "Paris"
    }
    private val results = object : FilteredLocations() {
        override val cities = object : ConnectLocationList() {
            override fun len() = 1L
            override fun get(index: Long) = paris
        }
        override val regions = null
        override val countries = null
    }
    private val controller = ConnectViewController()
    private val locations = LocationsViewController()
    private val device = DeviceLocal(openLocations = { locations })

    private fun scenario(block: TestScope.(UrnetworkPreferredLocationConnector) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block(UrnetworkPreferredLocationConnector(this))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `match wins once and cancels timeout despite duplicate updates and overlapping requests`() = scenario { connector ->
        connector.connect(selection, device, controller)
        connector.connect(selection, device, controller)
        assertEquals(1, locations.started)
        locations.listener.filteredLocationsChanged(null, "")
        assertNull(controller.requested)
        locations.listener.filteredLocationsChanged(results, "")
        locations.listener.filteredLocationsChanged(results, "")
        testScheduler.advanceUntilIdle()

        assertSame(paris, controller.requested)
        assertEquals(0, controller.bestAttempts)
        assertEquals(1, locations.stopped)
        assertEquals(1, locations.closed)
    }

    @Test
    fun `timeout ignores late match and releases the next request after a setup exception`() = scenario { connector ->
        connector.connect(selection, device, controller)
        testScheduler.advanceTimeBy(7_999)
        assertEquals(0, controller.bestAttempts)
        testScheduler.advanceUntilIdle()
        assertEquals(1, controller.bestAttempts)
        locations.listener.filteredLocationsChanged(results, "")
        assertNull(controller.requested)

        locations.failFilter = true
        connector.connect(selection, device, controller)
        assertEquals(2, controller.bestAttempts)
        locations.failFilter = false
        connector.connect(selection, device, controller)
        locations.listener.filteredLocationsChanged(results, "")
        testScheduler.advanceUntilIdle()

        assertSame(paris, controller.requested)
        assertEquals(2, controller.bestAttempts)
        assertEquals(3, locations.stopped)
        assertEquals(3, locations.closed)
    }

    @Test
    fun `connect exception still closes the controller and permits another lookup`() = scenario { connector ->
        controller.failConnect = true
        connector.connect(selection, device, controller)
        locations.listener.filteredLocationsChanged(results, "")
        assertNull(controller.requested)
        assertEquals(1, locations.closed)

        controller.failConnect = false
        connector.connect(selection, device, controller)
        locations.listener.filteredLocationsChanged(results, "")
        testScheduler.advanceUntilIdle()
        assertSame(paris, controller.requested)
        assertEquals(2, locations.closed)
        assertEquals(0, controller.bestAttempts)
    }
}
