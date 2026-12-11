package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertNull

class UrnetworkApiHelperGuardTest {

    @Test
    fun `account points returns null when bridge is stopped or device is absent`() = runTest {
        val stopped = UrnetworkApiHelper(
            deviceRef = AtomicReference<DeviceLocal?>(null),
            running = AtomicBoolean(false),
        )
        val runningWithoutDevice = UrnetworkApiHelper(
            deviceRef = AtomicReference<DeviceLocal?>(null),
            running = AtomicBoolean(true),
        )

        assertNull(stopped.fetchAccountPoints())
        assertNull(runningWithoutDevice.fetchAccountPoints())
    }

    @Test
    fun `account points translates a device API getter failure to null`() = runTest {
        val device = mockk<DeviceLocal>()
        every { device.api } throws IllegalStateException("SDK api unavailable")
        val helper = UrnetworkApiHelper(
            deviceRef = AtomicReference<DeviceLocal?>(device),
            running = AtomicBoolean(true),
        )

        assertNull(helper.fetchAccountPoints())
    }
}
