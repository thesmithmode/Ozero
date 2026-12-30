package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request
import java.util.UUID

private typealias WarpStartHandler =
    (WindowsPipeCaller, UUID, String, Boolean, Boolean, (WindowsWarpStartupStage) -> Unit) -> String

class WindowsNetworkServiceHostServeOnePipeMatrixTest {
    @Test
    fun `serve pipe routes successful requests and maps request failures then cleans up`() {
        val caller = WindowsPipeCaller("S-1-5-21-1", 7, 42, true)
        val leaseId = UUID(1, 2)
        val startId = UUID(3, 4)
        val stopId = UUID(5, 6)
        val healthId = UUID(7, 8)
        val warpId = UUID(9, 10)
        val badStartId = UUID(11, 12)
        val deniedId = UUID(15, 16)
        val genericId = UUID(17, 18)
        val warpGenericId = UUID(19, 20)
        val routePlan = requestRoutePlan()
        val operations = requestFailureOperations()
        val start = WindowsNetworkBrokerProtocol.Request.Start(startId, leaseId, routePlan)
        val stop = WindowsNetworkBrokerProtocol.Request.Stop(stopId, leaseId)
        val health = WindowsNetworkBrokerProtocol.Request.Health(healthId, leaseId)
        val warp = WindowsNetworkBrokerProtocol.Request.StartWarp(warpId, leaseId, "install-error", false, false)
        val badStart = WindowsNetworkBrokerProtocol.Request.Start(badStartId, leaseId, routePlan)
        val denied = WindowsNetworkBrokerProtocol.Request.Start(
            deniedId,
            leaseId,
            routePlan.copy(interfaceName = "denied"),
        )
        val generic = WindowsNetworkBrokerProtocol.Request.Start(
            genericId,
            leaseId,
            routePlan.copy(interfaceName = "broken"),
        )
        val warpGeneric = WindowsNetworkBrokerProtocol.Request.StartWarp(
            warpGenericId,
            leaseId,
            "generic-error",
            false,
            false,
        )
        val input = encodeRequests(
            listOf(
                start,
                stop,
                health,
                warp,
                badStart.copy(plan = routePlan.copy(interfaceName = "invalid")),
                denied,
                generic,
                warpGeneric,
            ),
        )
        val output = ByteArrayOutputStream()
        val pipe = Pointer(0x2222)
        val events = mutableListOf<String>()
        val io = PipeIoFake(caller, pipe, input, output, events)
        val journal = WindowsNetworkServiceJournal(Files.createTempDirectory("serve-pipe-matrix"))

        WindowsNetworkServiceHost.WinApi(nativeCalls = NativeCallsFake(), pipeIoOverride = io)
            .serveOnePipe(operations, journal)

        val responses = readResponses(output.toByteArray())
        assertEquals(
            listOf(
                WindowsNetworkBrokerProtocol.Response(startId, true),
                WindowsNetworkBrokerProtocol.Response(stopId, true),
                WindowsNetworkBrokerProtocol.Response(healthId, true, processExitCode = 17),
                WindowsNetworkBrokerProtocol.Response(warpId, false, errorCode = 12),
                WindowsNetworkBrokerProtocol.Response(badStartId, false, errorCode = 2),
                WindowsNetworkBrokerProtocol.Response(deniedId, false, errorCode = 2),
                WindowsNetworkBrokerProtocol.Response(genericId, false, errorCode = 1),
                WindowsNetworkBrokerProtocol.Response(warpGenericId, false, errorCode = 1),
            ),
            responses,
        )
        assertPipeCleanup(operations, caller, events)
    }

    @Test
    fun `missing console caller does not create a pipe`() {
        val events = mutableListOf<String>()
        val io = PipeIoFake(null, Pointer(0x2222), byteArrayOf(), ByteArrayOutputStream(), events)
        val journal = WindowsNetworkServiceJournal(Files.createTempDirectory("serve-pipe-missing"))
        WindowsNetworkServiceHost.WinApi(nativeCalls = NativeCallsFake(), pipeIoOverride = io)
            .serveOnePipe(OperationsFake(), journal)
        assertEquals(listOf("discover"), events)
    }

    @ParameterizedTest
    @ValueSource(strings = ["invalid", "denied", "unexpected"])
    fun `specific WARP journal checkpoints survive cleanup and never leak to the next request`(
        failure: String,
        @TempDir root: Path,
    ) {
        val stages = WindowsWarpStartupStage.entries.filter { it.responseCode != 0 }
        val lease = UUID.randomUUID()
        val requests = stages.map { Request.StartWarp(UUID.randomUUID(), lease, it.name, false, true) } +
            Request.StartWarp(UUID.randomUUID(), lease, "unstaged", false, true)
        val operations = OperationsFake().apply {
            onStartWarp = { _, _, config, _, _, report ->
                report(WindowsWarpStartupStage.PLAN_VALIDATION_STARTED)
                if (config != "unstaged") {
                    val stage = WindowsWarpStartupStage.valueOf(config)
                    report(stage)
                    if (stage.responseCode >= 15) report(WindowsWarpStartupStage.FAILED_PENDING_JOURNAL)
                    report(WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE)
                }
                when (failure) {
                    "invalid" -> throw IllegalArgumentException()
                    "denied" -> throw SecurityException()
                    else -> error("startup")
                }
            }
        }

        val responses = serve(root, operations, requests)

        assertEquals(requests.map { it.requestId }, responses.map { it.requestId })
        assertTrue(responses.none { it.ok })
        val genericCode = if (failure == "unexpected") 1 else 2
        assertEquals(stages.map { it.responseCode } + genericCode, responses.map { it.errorCode })
        assertEquals(List(requests.size) { "startWarp" }, operations.calls)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `successful service dispatch isolates interface process and policy response fields`(
        ipv6: Boolean,
        @TempDir root: Path,
    ) {
        val lease = UUID.randomUUID()
        val attachment = UUID.randomUUID()
        val flow = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = "ozero",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.1/32"),
        )
        val hev = Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = plan.interfaceName,
            mtu = plan.mtu,
            ipv4Address = "198.18.0.1",
            ipv6Address = if (ipv6) "fc00::1" else null,
            udpMode = ipv6,
            wintunRingCapacityBytes = 4_194_304L,
            startupGraceMillis = 250,
            routePlan = plan,
        )
        val policy = plan.copy(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "149.154.175.50/32")),
        )
        val requests = listOf(
            Request.StartWarp(UUID.randomUUID(), lease, "[Interface]", false, true),
            Request.AttachWarpPolicy(UUID.randomUUID(), lease, attachment, policy),
            Request.PermitWarpFlow(UUID.randomUUID(), lease, flow, "ozeroWarp", 7, "10.0.0.1", 42000, "149.154.175.50"),
            Request.ReleaseWarpFlow(UUID.randomUUID(), lease, flow),
            Request.DetachWarpPolicy(UUID.randomUUID(), lease, attachment),
            Request.Stop(UUID.randomUUID(), lease),
            Request.Start(UUID.randomUUID(), UUID.randomUUID(), policy),
            hev.copy(
                requestId = UUID.randomUUID(),
                routePlan = plan.copy(warpTelegramRoutes = policy.warpTelegramRoutes),
            ),
            hev,
            Request.Health(UUID.randomUUID(), hev.leaseId),
            Request.Stop(UUID.randomUUID(), hev.leaseId),
        )
        val operations = OperationsFake().apply { onStartWarp = { _, _, _, _, _, _ -> "ozero123456789" } }

        val responses = serve(root, operations, requests)

        assertEquals(
            listOf("startWarp", "release", "detach", "stop", "startHev", "health", "stop"),
            operations.calls,
        )
        assertEquals(requests.map { it.requestId }, responses.map { it.requestId })
        assertEquals(
            listOf(true, false, false, true, true, true, false, false, true, true, true),
            responses.map { it.ok },
        )
        assertEquals(listOf(0, 2, 2, 0, 0, 0, 2, 2, 0, 0, 0), responses.map { it.errorCode })
        assertEquals("ozero123456789", responses.first().tunnelInterfaceName)
        assertTrue(responses.drop(1).all { it.tunnelInterfaceName == null })
        assertEquals(requests.map { if (it is Request.Health) 17 else null }, responses.map { it.processExitCode })
    }

    @Test
    fun `identity change aborts the next frame and releases only the original caller`(@TempDir root: Path) {
        val caller = WindowsPipeCaller("S-1-5-21-1", 7, 42, true)
        val operations = OperationsFake()
        val input = ByteArrayOutputStream()
        val health = Request.Health(UUID(1, 2), UUID(3, 4))
        DataOutputStream(input).use { stream ->
            repeat(2) { WindowsNetworkBrokerProtocol.writeFrame(stream, WindowsNetworkBrokerProtocol.encode(health)) }
        }
        val events = mutableListOf<String>()
        val output = ByteArrayOutputStream()
        val io = PipeIoFake(caller, Pointer(1), input.toByteArray(), output, events).apply {
            authenticateCaller = { if ("flush" in events) caller.copy(sessionId = 8) else caller }
        }
        val host = WindowsNetworkServiceHost.WinApi(nativeCalls = NativeCallsFake(), pipeIoOverride = io)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            host.serveOnePipe(operations, WindowsNetworkServiceJournal(root))
        }

        assertEquals("Named-pipe caller identity changed during the connection", failure.message)
        assertEquals(listOf("health"), operations.calls)
        assertEquals(health.requestId, readResponses(output.toByteArray()).single().requestId)
        assertEquals(caller, operations.disconnectedCaller)
        assertEquals(listOf("authenticate", "disconnect", "close", "clear"), events.takeLast(4))
    }

    @Test
    fun `blocking mode failure closes the pipe before authentication`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1", 7, 42, true)
        val io = PipeIoFake(caller, Pointer(1), byteArrayOf(), ByteArrayOutputStream(), events)
        val host = WindowsNetworkServiceHost.WinApi(nativeCalls = NativeCallsFake(modeResult = 0), pipeIoOverride = io)

        val failure = assertThrows(IllegalStateException::class.java) {
            host.serveOnePipe(OperationsFake(), WindowsNetworkServiceJournal(root))
        }

        assertEquals("Could not restore blocking mode on the connected broker pipe", failure.message)
        assertEquals(listOf("discover", "create", "await", "pid", "disconnect", "close", "clear"), events)
    }

    @Test
    fun `guard operations retain the authenticated caller and HEV identity`(@TempDir root: Path) {
        val id = UUID.randomUUID()
        val operations = OperationsFake()
        val requests = listOf(
            Request.TransferHevToGuard(UUID.randomUUID(), id),
            Request.StopHevGuard(UUID.randomUUID(), id),
        )
        val responses = serve(root, operations, requests)
        assertTrue(responses.all { it.ok })
        assertEquals(listOf("transfer:$id", "stopGuard:$id"), operations.calls)
        assertEquals(listOf(operations.disconnectedCaller, operations.disconnectedCaller), operations.guardCallers)
    }

    private fun serve(
        root: Path,
        operations: OperationsFake,
        requests: List<Request>,
    ): List<WindowsNetworkBrokerProtocol.Response> {
        val caller = WindowsPipeCaller("S-1-5-21-1", 7, 42, true)
        val input = ByteArrayOutputStream()
        DataOutputStream(input).use { stream ->
            requests.forEach {
                WindowsNetworkBrokerProtocol.writeFrame(stream, WindowsNetworkBrokerProtocol.encode(it))
            }
        }
        val output = ByteArrayOutputStream()
        val events = mutableListOf<String>()
        val io = PipeIoFake(caller, Pointer(0x2222), input.toByteArray(), output, events)
        WindowsNetworkServiceHost.WinApi(nativeCalls = NativeCallsFake(), pipeIoOverride = io)
            .serveOnePipe(operations, WindowsNetworkServiceJournal(root))
        assertEquals(caller, operations.disconnectedCaller)
        assertEquals(requests.size, events.count { it == "flush" })
        assertEquals(listOf("disconnect", "close", "clear"), events.takeLast(3))
        return readResponses(output.toByteArray())
    }

    private fun readResponses(bytes: ByteArray): List<WindowsNetworkBrokerProtocol.Response> {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        return buildList {
            while (input.available() > 0) {
                val length = WindowsNetworkBrokerProtocol.readFrameLength(input)
                add(
                    WindowsNetworkBrokerProtocol.decodeResponse(
                        WindowsNetworkBrokerProtocol.readFrameBody(input, length),
                    ),
                )
            }
        }
    }

    private class PipeIoFake(
        private val caller: WindowsPipeCaller?,
        private val pipe: Pointer,
        bytes: ByteArray,
        private val output: ByteArrayOutputStream,
        private val events: MutableList<String>,
    ) : WindowsNetworkServicePipeIo {
        var authenticateCaller: (WindowsPipeCaller) -> WindowsPipeCaller = { it }
        private val input = ByteArrayInputStream(bytes)
        override fun activeConsoleCaller(): WindowsPipeCaller? {
            events += "discover"
            return caller
        }
        override fun createPipeForCaller(caller: WindowsPipeCaller): Pointer {
            events += "create"
            assertSame(this.caller, caller)
            return pipe
        }
        override fun awaitClient(pipe: Pointer): Boolean {
            events += "await"
            return true
        }
        override fun clientProcessId(pipe: Pointer): Int {
            events += "pid"
            return 42
        }
        override fun authenticate(pipe: Pointer, caller: WindowsPipeCaller, pid: Int): WindowsPipeCaller {
            events += "authenticate"
            assertSame(this.caller, caller)
            assertEquals(42, pid)
            return authenticateCaller(caller)
        }
        override fun input(pipe: Pointer) = input
        override fun output(pipe: Pointer) = output
        override fun flush(pipe: Pointer) {
            events += "flush"
        }
        override fun disconnect(pipe: Pointer) {
            events += "disconnect"
        }
        override fun close(pipe: Pointer) {
            events += "close"
        }
        override fun clearActivePipe() {
            events += "clear"
        }
    }

    private class NativeCallsFake(private val modeResult: Int = 1) : WindowsNetworkServiceNativeCalls {
        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "SetNamedPipeHandleState" -> modeResult
            else -> error("Unexpected kernel32 call: $name")
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int =
            error("Unexpected advapi32 call: $name")

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected kernel32 pointer call: $name")

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected advapi32 pointer call: $name")

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int =
            error("Unexpected WTS call: $name")

        override fun lastError(): Int = 0
    }

    private class OperationsFake : WindowsNetworkBrokerOperations {
        val calls = mutableListOf<String>()
        var disconnectedCaller: WindowsPipeCaller? = null
        val guardCallers = mutableListOf<WindowsPipeCaller>()
        var onStart: (WindowsPipeCaller, UUID, RoutePlan) -> Unit = { _, _, _ -> }
        var onStartWarp: WarpStartHandler = { _, _, _, _, _, _ -> "ozero123" }

        override fun start(caller: WindowsPipeCaller, leaseId: UUID, plan: RoutePlan) {
            calls += "start"
            onStart(caller, leaseId, plan)
        }
        override fun startWarp(
            caller: WindowsPipeCaller,
            leaseId: UUID,
            configIni: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
            onStartupStage: (WindowsWarpStartupStage) -> Unit,
        ): String {
            calls += "startWarp"
            return onStartWarp(caller, leaseId, configIni, bypassLan, egressOnly, onStartupStage)
        }
        override fun startHev(caller: WindowsPipeCaller, request: WindowsNetworkBrokerProtocol.Request.StartHev) {
            calls += "startHev"
        }
        override fun transferHevToGuard(caller: WindowsPipeCaller, leaseId: UUID) {
            calls += "transfer:$leaseId"
            guardCallers += caller
        }
        override fun stopHevGuard(caller: WindowsPipeCaller, leaseId: UUID) {
            calls += "stopGuard:$leaseId"
            guardCallers += caller
        }
        override fun attachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID, plan: RoutePlan) {
            calls += "attach"
        }
        override fun detachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID) {
            calls += "detach"
        }
        override fun stop(caller: WindowsPipeCaller, leaseId: UUID) {
            calls += "stop"
        }
        override fun permitWarpFlow(
            caller: WindowsPipeCaller,
            leaseId: UUID,
            flowId: UUID,
            interfaceName: String,
            interfaceIndex: Int,
            localAddress: String,
            localPort: Int,
            remoteAddress: String,
        ) {
            calls += "permit"
        }
        override fun releaseWarpFlow(caller: WindowsPipeCaller, leaseId: UUID, flowId: UUID) {
            calls += "release"
        }
        override fun hevExitCode(caller: WindowsPipeCaller, leaseId: UUID): Int? {
            calls += "health"
            return 17
        }
        override fun releaseAfterPipeDisconnect(caller: WindowsPipeCaller) {
            disconnectedCaller = caller
        }
    }

    private fun requestFailureOperations() = OperationsFake().apply {
        onStartWarp = { _, _, config, _, _, stage ->
            if (config == "install-error") {
                stage(WindowsWarpStartupStage.FAILED_TUNNEL_INSTALL)
                error("install failed")
            } else {
                error("warp failed without a startup stage")
            }
        }
        onStart = { _, _, plan ->
            when (plan.interfaceName) {
                "invalid" -> throw IllegalArgumentException("invalid start")
                "denied" -> throw SecurityException("denied")
                "broken" -> error("unexpected start failure")
                else -> Unit
            }
        }
    }

    private fun assertPipeEvents(events: List<String>) {
        val expectedEvents = buildList {
            addAll(listOf("discover", "create", "await", "pid", "authenticate"))
            repeat(8) { index ->
                add("flush")
                if (index < 7) add("authenticate")
            }
            addAll(listOf("disconnect", "close", "clear"))
        }
        assertEquals(expectedEvents, events)
    }

    private fun requestRoutePlan() = RoutePlan(
        "ozeroTun0",
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.1/32"),
        fwmark = null,
    )

    private fun encodeRequests(requests: List<Request>): ByteArray {
        val frames = requests.map(WindowsNetworkBrokerProtocol::encode)
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out -> frames.forEach { WindowsNetworkBrokerProtocol.writeFrame(out, it) } }
        }.toByteArray()
    }

    private fun assertPipeCleanup(
        operations: OperationsFake,
        caller: WindowsPipeCaller,
        events: List<String>,
    ) {
        assertEquals(
            listOf("start", "stop", "health", "startWarp", "start", "start", "start", "startWarp"),
            operations.calls,
        )
        assertEquals(caller, operations.disconnectedCaller)
        assertPipeEvents(events)
        assertTrue(operations.calls.size == 8)
    }
}
