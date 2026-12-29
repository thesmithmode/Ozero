package ru.ozero.engineurnetwork

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngineUrnetworkPrivacyTest {
    @Test
    fun `bridge exceptions preserve operation events without private data`() = runTest {
        val messages = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = object : PersistentLogger {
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
        try {
            val failure = IllegalStateException("private-sdk-secret")
            val bridge = mockk<UrnetworkSdkBridge>(relaxed = true)
            coEvery { bridge.start(any(), any(), any(), any()) } returns UrnetworkSdkBridge.StartResult.Success
            every { bridge.setPreferredLocation(any()) } throws failure
            every { bridge.applyPerformanceProfile(any(), any(), any()) } throws failure
            every { bridge.setProvidePaused(any()) } throws failure
            every { bridge.setProvideControlMode(any()) } throws failure
            every { bridge.setProvideNetworkMode(any()) } throws failure
            every { bridge.isRunning() } returns true
            every { bridge.selectedLocation() } returns null
            every { bridge.connectBestAvailable() } throws failure
            val bootstrapper = mockk<UrnetworkJwtBootstrapper>()
            coEvery { bootstrapper.ensureClientJwt() } returns UrnetworkJwtBootstrapper.Result.AlreadyPresent
            val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(byClientJwt = "fixture"))
            val engine = EngineUrnetwork(store, bridge, bootstrapper, backgroundScope)
            assertIs<StartResult.Success>(engine.start(EngineConfig.Urnetwork(jwtToken = ""), Upstream.None))
            val result = assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
            assertEquals("recover failed", result.reason)
            assertEquals(
                listOf(
                    "setPreferredLocation threw",
                    "applyPerformanceProfile threw",
                    "setProvidePaused threw",
                    "setProvideControlMode threw",
                    "setProvideNetworkMode threw",
                    "recover threw",
                ),
                messages,
            )
            assertTrue(errors.isEmpty())
            assertTrue(messages.none { it.contains("private-sdk-secret") })
        } finally {
            PersistentLoggers.instance = previous
        }
    }
}
