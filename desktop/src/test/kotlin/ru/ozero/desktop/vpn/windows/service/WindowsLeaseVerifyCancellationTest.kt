package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsLeaseVerifyCancellationTest {
    @Test
    fun `timed out verification cancels the old pipe and stop retries through a new one`() {
        val original = Pipe(blockVerify = true)
        val recovery = Pipe(blockVerify = false)
        val pipes = ArrayDeque(listOf(original, recovery))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val session = client.startWarpSession("fixture", false, false)
        val failure = assertThrows(IllegalStateException::class.java) { session.verifyWarpLease() }
        assertEquals("Windows service lease verification timed out", failure.message)
        assertTrue(original.cancelled.await(1, TimeUnit.SECONDS))
        session.close()
        assertEquals(1, original.closes)
        assertEquals(1, recovery.stops)
        assertEquals(1, recovery.closes)
    }

    private class Pipe(private val blockVerify: Boolean) : WindowsNetworkBrokerTransport, WindowsCancellableBrokerPipe {
        val cancelled = CountDownLatch(1)
        var closes = 0
        var stops = 0
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request) = exchange(request) {}
        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response {
            if (request is WindowsNetworkBrokerProtocol.Request.VerifyLease && blockVerify) {
                if (!cancelled.await(15, TimeUnit.SECONDS)) throw IOException("cancel not delivered")
                throw IOException("cancelled")
            }
            return WindowsNetworkBrokerProtocol.Response(request.requestId, true, tunnelInterfaceName = "ozeroWarp1")
        }
        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
            stops++
            return true
        }
        override fun cancelPendingIo() {
            cancelled.countDown()
        }
        override fun close() {
            closes++
        }
    }
}
