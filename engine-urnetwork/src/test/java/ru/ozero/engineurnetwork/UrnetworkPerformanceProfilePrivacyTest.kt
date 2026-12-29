package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UrnetworkPerformanceProfilePrivacyTest {
    @Test
    fun `performance profile failure does not log exception data`() {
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
            every { device.performanceProfile = any() } throws IllegalStateException("private-profile-secret")
            applyUrnetworkPerformanceProfile(device, UrnetworkWindowType.SPEED, true, false)
            assertEquals(listOf("applyPerformanceProfile threw"), messages)
            assertTrue(errors.isEmpty())
        } finally {
            PersistentLoggers.instance = previous
        }
    }
}
