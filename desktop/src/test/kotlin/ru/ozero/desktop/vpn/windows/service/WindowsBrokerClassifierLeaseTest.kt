package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsBrokerClassifierLeaseTest {
    @Test
    fun `classifier lease owns one runtime and closes after dependent routes`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                val state = if (requests.any { it is WindowsNetworkBrokerProtocol.Request.RegisterClassifier }) {
                    WindowsDirectClassifierState.REGISTERED
                } else {
                    WindowsDirectClassifierState.READY
                }
                return WindowsNetworkBrokerProtocol.Response(request.requestId, true, processExitCode = state.wireCode)
            }
            override fun close() = Unit
        }
        val id = UUID.randomUUID()
        var routesActive = true
        var closed = 0
        val root = Path.of("/protected").toAbsolutePath()
        val lease = WindowsBrokerClassifierLease(id, pipe, { pipe }, { pipe }, { routesActive }, { closed++ }, root)
        assertEquals(root.resolve("Ozero/ClassifierRuntime/$id/sing-box.exe"), lease.executable)
        lease.prepare()
        lease.register(123)
        assertThrows(IllegalStateException::class.java) { lease.close() }
        routesActive = false
        lease.close()
        lease.close()
        assertEquals(1, closed)
        assertEquals(
            listOf("PrepareClassifier", "ClassifierState", "RegisterClassifier", "ClassifierState", "StopClassifier"),
            requests.map { it.javaClass.simpleName },
        )
    }

    @Test
    fun `invalid state and old service refusal cannot publish a classifier`() {
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(request: WindowsNetworkBrokerProtocol.Request) =
                WindowsNetworkBrokerProtocol.Response(request.requestId, true, processExitCode = 999)
            override fun close() = Unit
        }
        val lease = WindowsBrokerClassifierLease(
            UUID.randomUUID(), pipe, { pipe }, { pipe }, { false }, {}, Path.of("/protected"),
        )
        assertThrows(IllegalStateException::class.java) { lease.prepare() }
        lease.close()
    }
}
