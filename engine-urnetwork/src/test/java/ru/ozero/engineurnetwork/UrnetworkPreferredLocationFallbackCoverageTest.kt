package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkPreferredLocationFallbackCoverageTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setMainDispatcher() {
        kotlinx.coroutines.Dispatchers.setMain(mainDispatcher)
    }

    @AfterEach
    fun resetMainDispatcher() {
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test
    fun `missing locations controller falls back to best available and allows next attempt`() =
        runTest(mainDispatcher) {
            var attempts = 0
            val device = DeviceLocal(openLocations = {
                attempts++
                if (attempts == 3) error("SDK controller unavailable")
                null
            })
            val connectViewController = mockk<ConnectViewController>(relaxed = true)
            val connector = UrnetworkPreferredLocationConnector(
                CoroutineScope(SupervisorJob() + mainDispatcher),
            )

            val selection = UrnetworkLocationSelection("US", "California", "San Francisco")
            connector.connect(selection, device, connectViewController)
            connector.connect(selection, device, connectViewController)

            assertEquals(2, attempts)
            verify(exactly = 2) { connectViewController.connectBestAvailable() }

            connector.connect(selection, device, connectViewController)
            assertEquals(3, attempts)
            verify(exactly = 3) { connectViewController.connectBestAvailable() }
        }
}
