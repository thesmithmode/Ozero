package ru.ozero.enginewarp

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.VpnSocketProtector
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RealWarpSdkBridgeIpv6FallbackTest {
    @Test
    fun `successful v4 protection keeps tunnel when v6 protection is unavailable`() = runTest {
        val runtime = FixedSocketAwgRuntime(v4 = 101, v6 = 202)
        val bridge = RealWarpSdkBridge(runtime)
        val protectedDescriptors = mutableListOf<Int>()
        val protector = VpnSocketProtector { fd ->
            protectedDescriptors += fd
            fd == 101
        }

        bridge.reprotectSockets()
        assertTrue(protectedDescriptors.isEmpty(), "reprotect before attach should be a no-op")

        val attach = bridge.attachTun(
            tunnelName = "ozero-warp",
            tunFd = 5,
            iniConfig = VALID_INI,
            uapiPath = "/tmp/warp-coverage-test",
            protector = protector,
        )

        assertIs<WarpSdkBridge.AttachResult.Success>(attach)
        assertEquals(listOf(101, 202), protectedDescriptors)
        assertEquals(0, runtime.turnOffCalls, "v6 protection failure should retain the protected v4 tunnel")
        assertTrue(bridge.isRunning())

        bridge.reprotectSockets()
        assertEquals(listOf(101, 202, 101, 202), protectedDescriptors)

        bridge.detachTun()
        assertEquals(1, runtime.turnOffCalls)
        bridge.reprotectSockets()
        assertEquals(listOf(101, 202, 101, 202), protectedDescriptors, "reprotect after detach should be a no-op")
    }

    private class FixedSocketAwgRuntime(
        private val v4: Int,
        private val v6: Int,
    ) : AwgRuntime {
        var turnOffCalls = 0

        override fun turnOn(name: String, tunFd: Int, ini: String, uapiPath: String): Int = 7
        override fun turnOff(handle: Int) {
            turnOffCalls++
        }

        override fun getSocketV4(handle: Int): Int = v4
        override fun getSocketV6(handle: Int): Int = v6
        override fun turnOnAndGetSockets(name: String, tunFd: Int, ini: String, uapiPath: String) =
            AwgTurnOnResult(handle = 7, socketV4Fd = v4, socketV6Fd = v6)
    }

    private companion object {
        val VALID_INI = """
            [Interface]
            PrivateKey = ${syntheticBase64Key(5)}
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = xTIBA9rboUyYM73OZE9hQNwY9DYBJ7cT/AKO1S6jPBI=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 1.2.3.4:51820
        """.trimIndent()
    }
}
