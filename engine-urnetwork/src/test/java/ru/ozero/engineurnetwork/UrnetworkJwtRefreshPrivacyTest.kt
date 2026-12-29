package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Sub
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UrnetworkJwtRefreshPrivacyTest {
    @Test
    fun `refresh failures are reported without third party exception data`() = runTest {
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
            var stored = UrnetworkConfig()
            var fail = true
            val store = object : UrnetworkConfigStore {
                override fun config() = flowOf(stored)
                override suspend fun update(transform: (UrnetworkConfig) -> UrnetworkConfig) {
                    if (fail) error("private-config-value")
                    stored = transform(stored)
                }
            }
            val refresh = UrnetworkJwtRefresh(this, store)
            val rejected = spyk(DeviceLocal())
            every { rejected.addJwtRefreshListener(any()) } throws IllegalStateException("private-listener-value")
            refresh.attachJwtRefreshListener(rejected, "initial", "node")
            val device = DeviceLocal()
            refresh.attachJwtRefreshListener(device, "initial", "node")
            device.refreshListener!!.jwtRefreshed("renewed")
            runCurrent()
            fail = false
            device.refreshListener!!.jwtRefreshed("renewed")
            runCurrent()
            assertEquals("renewed", stored.byClientJwt)
            refresh.closeJwtRefreshListener(Sub { error("private-close-value") })
            assertEquals(
                listOf(
                    "node: credential refresh listener threw",
                    "node: credential refresh persist threw",
                    "credential refresh listener close threw",
                ),
                messages,
            )
            assertTrue(errors.isEmpty())
        } finally {
            PersistentLoggers.instance = previous
        }
    }
}
