package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UrnetworkProvideControlPrivacyTest {
    @Test
    fun `provide failures retain events without logging exception data`() {
        val messages = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val logger = object : PersistentLogger {
            override fun trace(tag: String, msg: String) = Unit
            override fun debug(tag: String, msg: String) = Unit
            override fun info(tag: String, msg: String) = Unit
            override fun warn(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }
            override fun error(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }
        }
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = logger
        try {
            val device = spyk(DeviceLocal())
            val failure = IllegalStateException("private-provide-secret")
            every { device.providePaused = any() } throws failure
            every { device.provideControlMode = any() } throws failure
            every { device.provideNetworkMode = any() } throws failure
            val control = UrnetworkProvideControl(AtomicReference<DeviceLocal?>(device), AtomicBoolean(true))
            control.setProvidePaused(true)
            control.setProvideControlMode(UrnetworkProvideControlMode.AUTO)
            control.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
            assertEquals(
                listOf(
                    "setProvidePaused(true) threw",
                    "setProvideControlMode(${UrnetworkProvideControlMode.AUTO.rawValue}) threw",
                    "setProvideNetworkMode(${UrnetworkProvideNetworkMode.ALL.rawValue}) threw",
                ),
                messages,
            )
            assertTrue(errors.isEmpty())
            assertTrue(messages.none { it.contains("private-provide-secret") })
        } finally {
            PersistentLoggers.instance = previous
        }
    }
}
