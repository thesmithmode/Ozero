package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

/** Unprivileged UI client. It talks only to the installed service at its fixed local pipe name. */
class WindowsNetworkBrokerClient : RouteConfigurator {
    @Volatile private var activeLease: BrokerLease? = null

    override fun activate(plan: RoutePlan): AutoCloseable {
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        val existing = activeLease
        if (existing != null) {
            require(existing.warpEgressOnly) { "A policy route cannot attach to this Windows service lease" }
            require(plan.warpTelegramRoutes.isNotEmpty()) {
                "Only a WARP policy route plan can attach to the active WARP egress lease"
            }
            return existing.attachWarpPolicy(plan)
        }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP route targets require an active typed WARP egress lease"
        }
        val connection = PipeConnection.open()
        val leaseId = UUID.randomUUID()
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Start(UUID.randomUUID(), leaseId, plan),
            )
            return BrokerLease(this, connection, leaseId).also { active ->
                synchronized(this) {
                    check(activeLease == null) { "A Windows network service lease is already connected" }
                    activeLease = active
                }
            }
        } catch (failure: Throwable) {
            connection.close()
            throw RouteConfigurationException("Windows network service could not activate the route lease", failure)
        }
    }

    /** Starts WARP through the installed system service; no local process or elevation path exists here. */
    internal fun startWarpSession(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
    ): WindowsWarpBrokerSession {
        val connection = PipeConnection.open()
        val leaseId = UUID.randomUUID()
        try {
            val response = connection.exchange(
                WindowsNetworkBrokerProtocol.Request.StartWarp(
                    UUID.randomUUID(), leaseId, configIni, bypassLan, egressOnly,
                ),
            )
            val interfaceName = requireNotNull(response.tunnelInterfaceName) {
                "Windows network service did not return the WARP tunnel identity"
            }
            val lease = BrokerLease(this, connection, leaseId, warpEgressOnly = egressOnly)
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            return WindowsWarpBrokerSession(interfaceName, lease)
        } catch (failure: Throwable) {
            connection.close()
            throw RouteConfigurationException("Windows network service could not start the WARP tunnel", failure)
        }
    }

    internal fun startHevSession(request: WindowsNetworkBrokerProtocol.Request.StartHev): HevProcessHandle {
        val connection = PipeConnection.open()
        try {
            connection.exchange(request)
            val lease = BrokerLease(this, connection, request.leaseId)
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            return BrokerHevProcessHandle(lease)
        } catch (failure: Throwable) {
            connection.close()
            throw RouteConfigurationException("Windows network service could not start HEV", failure)
        }
    }

    internal fun permitWarpTelegramFlow(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable {
        val lease = activeLease ?: throw IllegalStateException("No Windows route lease is connected to the service")
        return lease.permitWarpTelegramFlow(flow)
    }

    /** Authenticated, read-only transport check used by the installed-service CI smoke. */
    fun healthCheck() {
        healthCheck(UUID.randomUUID()) {}
    }

    /** Emits only fixed stage names; the request ID links this client trace to the service journal. */
    internal fun healthCheck(requestId: UUID, onStage: (String) -> Unit) {
        val active = activeLease
        if (active != null) {
            onStage("active-lease-health-entered")
            active.healthCheck()
            onStage("active-lease-health-returned")
            return
        }
        onStage("pipe-open-entered")
        val connection = PipeConnection.open(onStage)
        onStage("pipe-open-returned")
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Health(requestId, UUID.randomUUID()),
                onStage,
            )
        } catch (failure: Throwable) {
            onStage("health-check-failed")
            throw failure
        } finally {
            onStage("pipe-close-entered")
            connection.close()
            onStage("pipe-closed")
        }
    }

    internal class BrokerLease(
        private val client: WindowsNetworkBrokerClient,
        private val connection: WindowsBrokerPipe,
        private val leaseId: UUID,
        val warpEgressOnly: Boolean = false,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val flows = linkedMapOf<UUID, FlowLease>()
        private var policyAttachment: BrokerPolicyAttachment? = null

        @Synchronized
        fun attachWarpPolicy(plan: RoutePlan): AutoCloseable {
            check(!closed.get()) { "Windows network service lease is closing" }
            check(policyAttachment == null) { "A WARP policy route is already attached" }
            val attachmentId = UUID.randomUUID()
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy(
                    UUID.randomUUID(), leaseId, attachmentId, plan,
                ),
            )
            lateinit var attachment: BrokerPolicyAttachment
            attachment = BrokerPolicyAttachment(
                detach = {
                    connection.exchange(
                        WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy(
                            UUID.randomUUID(), leaseId, attachmentId,
                        ),
                    )
                },
                onDetached = {
                    synchronized(this@BrokerLease) {
                        if (policyAttachment === attachment) policyAttachment = null
                    }
                },
            )
            policyAttachment = attachment
            return attachment
        }

        @Synchronized
        fun permitWarpTelegramFlow(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable {
            check(!closed.get()) { "Windows network service lease is closing" }
            val id = UUID.randomUUID()
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                    requestId = UUID.randomUUID(),
                    leaseId = leaseId,
                    flowId = id,
                    interfaceName = flow.interfaceName,
                    interfaceIndex = flow.interfaceIndex,
                    localAddress = flow.localAddress,
                    localPort = flow.localPort,
                    remoteAddress = flow.remoteAddress,
                ),
            )
            return FlowLease(id).also { flows[id] = it }
        }

        @Synchronized
        fun healthCheck(): WindowsNetworkBrokerProtocol.Response {
            check(!closed.get()) { "Windows network service lease is closed" }
            return connection.exchange(WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), leaseId))
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                synchronized(this) { flows.values.toList().forEach { it.close() } }
                synchronized(this) { policyAttachment }?.close()
                connection.exchange(WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), leaseId))
            } finally {
                client.clearLease(this)
                connection.close()
            }
        }

        @Synchronized
        private fun releaseFlow(id: UUID) {
            val flow = flows[id] ?: return
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow(UUID.randomUUID(), leaseId, id),
            )
            flows.remove(id)
            flow.markClosed()
        }

        private inner class FlowLease(private val id: UUID) : AutoCloseable {
            private val flowClosed = AtomicBoolean(false)
            override fun close() {
                if (!flowClosed.get()) releaseFlow(id)
            }
            fun markClosed() {
                flowClosed.set(true)
            }
        }
    }

    private class BrokerHevProcessHandle(private val lease: BrokerLease) : HevProcessHandle {
        private val exit = CompletableFuture<Int>()
        private val poller = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ozero-windows-hev-status").apply { isDaemon = true }
        }
        private val poll: ScheduledFuture<*> = poller.scheduleWithFixedDelay(
            ::pollExit,
            250,
            250,
            TimeUnit.MILLISECONDS,
        )
        override val onExit: CompletionStage<Int> = exit
        override val ownsRoutePlan: Boolean = true

        private fun pollExit() {
            if (exit.isDone) return
            try {
                val status = lease.healthCheck().processExitCode
                if (status != null) {
                    exit.complete(status)
                    poll.cancel(false)
                    poller.shutdown()
                }
            } catch (failure: Throwable) {
                exit.completeExceptionally(failure)
                poll.cancel(false)
                poller.shutdown()
            }
        }

        override fun isAlive(): Boolean = !exit.isDone && lease.healthCheck().processExitCode == null

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L)
            return try {
                exit.get(timeoutMillis, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            } catch (failure: ExecutionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for service HEV", interrupted)
            }
        }

        override fun exitCodeOrNull(): Int? {
            if (!exit.isDone) return null
            return try {
                exit.getNow(null)
            } catch (failure: java.util.concurrent.CompletionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            }
        }

        override fun close() {
            poll.cancel(false)
            poller.shutdownNow()
            lease.close()
            exit.complete(0)
        }
    }

    @Synchronized
    private fun clearLease(lease: BrokerLease) {
        if (activeLease === lease) activeLease = null
    }

    companion object {
        val shared = WindowsNetworkBrokerClient()
    }

    private class PipeConnection private constructor(
        private val handle: Pointer,
        private val api: Api,
    ) : WindowsBrokerPipe {
        private val input = DataInputStream(HandleInputStream(handle, api))
        private val output = DataOutputStream(HandleOutputStream(handle, api))

        @Synchronized
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
            exchange(request) {}

        @Synchronized
        fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response {
            onStage("request-write-entered")
            WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(request))
            onStage("request-write-complete")
            onStage("response-read-entered")
            val response = WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.readFrame(input))
            onStage("response-decoded")
            require(response.requestId == request.requestId) {
                "Windows network service response did not match request"
            }
            onStage("response-correlated")
            if (!response.ok) {
                throw RouteConfigurationException("Windows network service rejected request (${response.errorCode})")
            }
            return response
        }

        override fun close() {
            api.close(handle)
        }

        companion object {
            private const val PIPE = "\\\\.\\pipe\\OzeroNetworkBroker"
            private const val WAIT_TIMEOUT = 10_000
            private const val GENERIC_READ = 0x80000000.toInt()
            private const val GENERIC_WRITE = 0x40000000
            private const val OPEN_EXISTING = 3
            private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

            fun open(onStage: (String) -> Unit = {}): PipeConnection {
                check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "Windows network service is available only on Windows"
                }
                val api = Api()
                onStage("wait-pipe-entered")
                val waitSucceeded = api.waitNamedPipe(WString(PIPE), WAIT_TIMEOUT) != 0
                val waitError = if (waitSucceeded) 0 else Native.getLastError()
                onStage("wait-pipe-returned succeeded=$waitSucceeded win32Error=$waitError")
                check(waitSucceeded) {
                    "Installed Ozero network service is unavailable (Win32 error $waitError)"
                }
                onStage("create-pipe-handle-entered")
                val handle = api.createFile(
                    WString(PIPE), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                    OPEN_EXISTING, 0, Pointer.NULL,
                )
                onStage("create-pipe-handle-returned")
                check(handle != null && Pointer.nativeValue(handle) != -1L) {
                    "Could not connect to installed Ozero network service"
                }
                try {
                    onStage("service-identity-check-entered")
                    api.verifyServiceServer(handle, onStage)
                    onStage("service-identity-verified")
                    return PipeConnection(handle, api)
                } catch (failure: Throwable) {
                    api.close(handle)
                    throw failure
                }
            }
        }
    }

    internal class WindowsWarpBrokerSession(
        val interfaceName: String,
        private val lease: AutoCloseable,
    ) : AutoCloseable {
        override fun close() = lease.close()
    }

    private class Api {
        private val kernel = WindowsSystemLibraries.kernel32
        private fun k(name: String): Function = kernel.getFunction(name, Function.ALT_CONVENTION)

        fun waitNamedPipe(name: WString, timeout: Int): Int = k("WaitNamedPipeW").invokeInt(arrayOf(name, timeout))
        fun createFile(
            name: WString,
            access: Int,
            share: Int,
            security: Pointer?,
            creation: Int,
            flags: Int,
            template: Pointer?,
        ): Pointer? = k("CreateFileW").invokePointer(arrayOf(name, access, share, security, creation, flags, template))

        fun read(handle: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(k("ReadFile").invokeInt(arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
                "Windows network service pipe read failed"
            }
            return count.getInt(0)
        }

        fun write(handle: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(k("WriteFile").invokeInt(arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
                "Windows network service pipe write failed"
            }
            return count.getInt(0)
        }

        fun close(handle: Pointer) {
            k("CloseHandle").invokeInt(arrayOf(handle))
        }

        fun verifyServiceServer(pipe: Pointer, onStage: (String) -> Unit) {
            val pidOut = Memory(4)
            val readPid = k("GetNamedPipeServerProcessId").invokeInt(arrayOf(pipe, pidOut)) != 0
            val pidError = if (readPid) 0 else Native.getLastError()
            onStage("service-identity-pid succeeded=$readPid win32Error=$pidError")
            check(readPid) { "Could not authenticate network service process" }
            val process = k("OpenProcess").invokePointer(
                arrayOf(0x1000, 0, pidOut.getInt(0)),
            )
            val opened = process != null && Pointer.nativeValue(process) != 0L
            val processError = if (opened) 0 else Native.getLastError()
            onStage("service-identity-process succeeded=$opened win32Error=$processError")
            checkNotNull(process?.takeIf { opened }) { "Could not authenticate network service process" }
            try {
                val path = Memory(32 * 1024L)
                val chars = Memory(4).also { it.setInt(0, 16 * 1024) }
                val queried = k("QueryFullProcessImageNameW").invokeInt(arrayOf(process, 0, path, chars)) != 0
                val imageError = if (queried) 0 else Native.getLastError()
                onStage("service-identity-image-query succeeded=$queried win32Error=$imageError")
                check(queried) { "Could not authenticate network service executable" }
                val actual = path.getWideString(0).replace('/', '\\')
                val programFiles = System.getenv("ProgramFiles")
                onStage("service-identity-program-files-present=${programFiles != null}")
                checkNotNull(programFiles) { "ProgramFiles is required for the Windows network service" }
                val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
                val matches = actual.equals(expected, ignoreCase = true)
                onStage("service-identity-path-matches=$matches")
                require(matches) { "Named-pipe server is not the installed Ozero network service" }
            } finally {
                k("CloseHandle").invokeInt(arrayOf(process))
            }
        }
    }

    private class HandleInputStream(private val handle: Pointer, private val api: Api) : java.io.InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val memory = Memory(length.toLong())
            val count = api.read(handle, memory, length)
            if (count == 0) return -1
            memory.read(0, buffer, offset, count)
            return count
        }
    }

    private class HandleOutputStream(private val handle: Pointer, private val api: Api) : java.io.OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            var written = 0
            while (written < length) {
                val size = minOf(length - written, 16 * 1024)
                val memory = Memory(size.toLong())
                memory.write(0, buffer, offset + written, size)
                val count = api.write(handle, memory, size)
                check(count > 0) { "Windows network service pipe write made no progress" }
                written += count
            }
        }
    }
}

internal interface WindowsBrokerPipe : AutoCloseable {
    fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response
}

internal class BrokerPolicyAttachment(
    private val detach: () -> Unit,
    private val onDetached: () -> Unit,
) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        detach()
        onDetached()
        closed = true
    }
}
