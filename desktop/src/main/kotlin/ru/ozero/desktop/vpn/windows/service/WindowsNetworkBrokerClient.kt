package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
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

internal data class WindowsPipeWaitResult(val succeeded: Boolean, val errorCode: Int)

/** Retries only the transient no-name window while the service recreates its pipe instance. */
internal object WindowsPipeAvailability {
    private const val ERROR_FILE_NOT_FOUND = 2
    private val retryDelayNanos = TimeUnit.MILLISECONDS.toNanos(50)

    fun await(
        timeoutMillis: Long,
        wait: (Int) -> WindowsPipeWaitResult,
        nowNanos: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = { nanos ->
            val millis = TimeUnit.NANOSECONDS.toMillis(nanos)
            val remainder = (nanos - TimeUnit.MILLISECONDS.toNanos(millis)).toInt()
            Thread.sleep(millis, remainder)
        },
    ) {
        require(timeoutMillis in 1..Int.MAX_VALUE.toLong()) { "Named-pipe wait timeout must be valid" }
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val startedAt = nowNanos()
        var lastError = ERROR_FILE_NOT_FOUND
        while (true) {
            val remainingNanos = timeoutNanos - (nowNanos() - startedAt)
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            if (remainingNanos <= 0 || waitMillis <= 0) break
            val result = wait(waitMillis.toInt())
            if (result.succeeded) return
            lastError = result.errorCode
            if (lastError != ERROR_FILE_NOT_FOUND) break
            val remainingAfterWait = timeoutNanos - (nowNanos() - startedAt)
            if (remainingAfterWait <= 0) break
            sleepNanos(minOf(retryDelayNanos, remainingAfterWait))
        }
        throw unavailable(lastError)
    }

    private fun unavailable(errorCode: Int) =
        IllegalStateException("Installed Ozero network service is unavailable (Win32 error $errorCode)")
}

internal class WindowsBrokerServiceStatus : Structure() {
    @JvmField var serviceType: Int = 0

    @JvmField var currentState: Int = 0

    @JvmField var controlsAccepted: Int = 0

    @JvmField var win32ExitCode: Int = 0

    @JvmField var serviceSpecificExitCode: Int = 0

    @JvmField var checkPoint: Int = 0

    @JvmField var waitHint: Int = 0

    @JvmField var processId: Int = 0

    @JvmField var serviceFlags: Int = 0

    override fun getFieldOrder(): List<String> = listOf(
        "serviceType", "currentState", "controlsAccepted", "win32ExitCode", "serviceSpecificExitCode",
        "checkPoint", "waitHint", "processId", "serviceFlags",
    )
}

internal class WindowsBrokerServiceConfig(memory: Pointer) : Structure(memory) {
    @JvmField var serviceType: Int = 0

    @JvmField var startType: Int = 0

    @JvmField var errorControl: Int = 0

    @JvmField var binaryPath: Pointer? = null

    @JvmField var loadOrderGroup: Pointer? = null

    @JvmField var tagId: Int = 0

    @JvmField var dependencies: Pointer? = null

    @JvmField var serviceStartName: Pointer? = null

    @JvmField var displayName: Pointer? = null

    override fun getFieldOrder(): List<String> = listOf(
        "serviceType", "startType", "errorControl", "binaryPath", "loadOrderGroup", "tagId",
        "dependencies", "serviceStartName", "displayName",
    )

    internal fun binaryPathOffset(): Int = fieldOffset("binaryPath")
}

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
        onStage: (String) -> Unit = {},
    ): WindowsWarpBrokerSession {
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        reportStage("broker-pipe-open-started")
        val connection = PipeConnection.open { stage ->
            reportStage(safePipeOpenStage(stage))
        }
        reportStage("broker-pipe-open-completed")
        val leaseId = UUID.randomUUID()
        try {
            reportStage("broker-start-request-started")
            val response = connection.exchange(
                WindowsNetworkBrokerProtocol.Request.StartWarp(
                    UUID.randomUUID(), leaseId, configIni, bypassLan, egressOnly,
                ),
                reportStage,
            )
            reportStage("broker-start-response-accepted")
            val interfaceName = requireNotNull(response.tunnelInterfaceName) {
                "Windows network service did not return the WARP tunnel identity"
            }
            val lease = BrokerLease(this, connection, leaseId, warpEgressOnly = egressOnly)
            reportStage("broker-lease-publication-started")
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            reportStage("broker-lease-published")
            return WindowsWarpBrokerSession(interfaceName, lease)
        } catch (failure: Throwable) {
            reportStage("broker-start-client-failed")
            connection.close()
            throw RouteConfigurationException("Windows network service could not start the WARP tunnel", failure)
        }
    }

    private fun safePipeOpenStage(stage: String): String = when {
        stage == "wait-pipe-entered" -> "broker-pipe-wait-started"
        stage.startsWith("wait-pipe-returned ") ->
            stage.safeWin32Result("wait-pipe-returned", "broker-pipe-wait")
        stage == "create-pipe-handle-entered" -> "broker-pipe-handle-create-started"
        stage.startsWith("create-pipe-handle-returned ") ->
            stage.safeWin32Result("create-pipe-handle-returned", "broker-pipe-handle-create")
        stage == "service-identity-check-entered" -> "broker-service-identity-check-started"
        stage.startsWith("service-identity-pid ") ->
            stage.safeWin32Result("service-identity-pid", "broker-service-pid-query")
        stage.startsWith("service-identity-scm-open ") ->
            stage.safeWin32Result("service-identity-scm-open", "broker-scm-open")
        stage.startsWith("service-identity-scm-service-open ") ->
            stage.safeWin32Result("service-identity-scm-service-open", "broker-scm-service-open")
        stage.startsWith("service-identity-scm-status ") ->
            stage.safeWin32Result("service-identity-scm-status", "broker-scm-service-status")
        stage.startsWith("service-identity-scm-config-size ") ->
            stage.safeWin32Code("broker-scm-config-size")
        stage.startsWith("service-identity-scm-config ") ->
            stage.safeWin32Result("service-identity-scm-config", "broker-scm-config")
        stage == "service-identity-program-files-present=true" -> "broker-program-files-present"
        stage == "service-identity-program-files-present=false" -> "broker-program-files-missing"
        stage.startsWith("service-identity-scm-matches=true ") -> "broker-service-identity-matched"
        stage.startsWith("service-identity-scm-matches=false ") -> "broker-service-identity-rejected"
        stage == "service-identity-verified" -> "broker-service-identity-verified"
        else -> "broker-pipe-open-stage-unclassified"
    }

    private fun String.safeWin32Result(prefix: String, stageCode: String): String {
        val result = Regex("^${Regex.escape(prefix)} succeeded=(true|false) ").find(this)?.groupValues?.get(1)
            ?: return "$stageCode-result-unavailable"
        if (result == "true") return "$stageCode-succeeded"
        return safeWin32Code("$stageCode-failed")
    }

    private fun String.safeWin32Code(stageCode: String): String {
        val errorCode = Regex("win32Error=(\\d+)$").find(this)?.groupValues?.get(1)?.toLongOrNull()
        return if (errorCode != null && errorCode in 0..MAX_WIN32_ERROR_CODE) {
            "$stageCode-win32-$errorCode"
        } else {
            "$stageCode-win32-unknown"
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
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        val active = activeLease
        if (active != null) {
            reportStage("active-lease-health-entered")
            try {
                active.healthCheck()
            } catch (failure: Throwable) {
                reportStage("active-lease-health-failed")
                throw failure
            }
            reportStage("active-lease-health-returned")
            return
        }
        reportStage("pipe-open-entered")
        val connection = PipeConnection.open { stage -> reportStage(safePipeOpenStage(stage)) }
        reportStage("pipe-open-returned")
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Health(requestId, UUID.randomUUID()),
                reportStage,
            )
        } catch (failure: Throwable) {
            reportStage("health-check-failed")
            throw failure
        } finally {
            reportStage("pipe-close-entered")
            connection.close()
            reportStage("pipe-closed")
        }
    }

    internal class BrokerLease(
        private val client: WindowsNetworkBrokerClient,
        private val connection: WindowsBrokerPipe,
        private val leaseId: UUID,
        val warpEgressOnly: Boolean = false,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        @Volatile private var terminalCloseFailure: Throwable? = null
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

        @Synchronized
        override fun close() {
            if (!closed.compareAndSet(false, true)) {
                terminalCloseFailure?.let { throw it }
                return
            }
            try {
                synchronized(this) { flows.values.toList().forEach { it.close() } }
                synchronized(this) { policyAttachment }?.close()
            } catch (failure: Throwable) {
                failTerminalClose(failure)
                throw failure
            }
            val stopped = try {
                connection.stop(WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), leaseId))
            } catch (failure: Throwable) {
                failTerminalClose(failure)
                throw failure
            }
            if (!stopped) {
                closed.set(false)
                throw RouteConfigurationException(
                    "Windows network service rejected the stop request",
                    DefinitiveWindowsBrokerStopRejection(),
                )
            }
            client.clearLease(this)
            try {
                connection.close()
            } catch (failure: Throwable) {
                terminalCloseFailure = failure
                throw failure
            }
        }

        private fun failTerminalClose(failure: Throwable) {
            client.clearLease(this)
            runCatching(connection::close).onFailure(failure::addSuppressed)
            terminalCloseFailure = failure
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
        private const val MAX_WIN32_ERROR_CODE = 0xFFFF_FFFFL

        internal fun isTrustedServiceIdentity(
            pipeServerPid: Int,
            servicePid: Int,
            serviceState: Int,
            serviceCommand: String,
            expectedCommand: String,
        ): Boolean =
            pipeServerPid > 0 &&
                servicePid == pipeServerPid &&
                serviceState == 4 &&
                serviceCommand.equals(expectedCommand, ignoreCase = true)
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
        ): WindowsNetworkBrokerProtocol.Response = exchangeResponse(request, onStage, rejectNegativeResponse = true)

        @Synchronized
        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean =
            exchangeResponse(request, {}, rejectNegativeResponse = false).ok

        private fun exchangeResponse(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
            rejectNegativeResponse: Boolean,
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
                onStage("response-rejected-code-${response.errorCode}")
                if (rejectNegativeResponse) {
                    throw RouteConfigurationException(
                        "Windows network service rejected request (${response.errorCode})",
                    )
                }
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

            fun open(onStage: (String) -> Unit = {}): PipeConnection {
                check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "Windows network service is available only on Windows"
                }
                val api = Api()
                onStage("wait-pipe-entered")
                WindowsPipeAvailability.await(
                    timeoutMillis = WAIT_TIMEOUT.toLong(),
                    wait = { remainingMillis ->
                        val waitSucceeded = api.waitNamedPipe(WString(PIPE), remainingMillis) != 0
                        val waitError = if (waitSucceeded) 0 else Native.getLastError()
                        onStage("wait-pipe-returned succeeded=$waitSucceeded win32Error=$waitError")
                        WindowsPipeWaitResult(waitSucceeded, waitError)
                    },
                )
                onStage("create-pipe-handle-entered")
                val handle = api.createFile(
                    WString(PIPE), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                    OPEN_EXISTING, 0, Pointer.NULL,
                )
                val opened = handle != null && Pointer.nativeValue(handle) != -1L
                val openError = if (opened) 0 else Native.getLastError()
                onStage("create-pipe-handle-returned succeeded=$opened win32Error=$openError")
                check(opened) {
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

        companion object {
            private const val SERVICE_NAME = "OzeroNetworkBroker"
            private const val SC_MANAGER_CONNECT = 0x0001
            private const val SERVICE_QUERY_CONFIG = 0x0001
            private const val SERVICE_QUERY_STATUS = 0x0004
            private const val SERVICE_RUNNING = 4
            private const val SC_STATUS_PROCESS_INFO = 0
            private const val MAX_SERVICE_CONFIG_BYTES = 64 * 1024
        }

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
            val pipeServerPid = pidOut.getInt(0)
            var manager: Pointer? = null
            var service: Pointer? = null
            try {
                manager = openServiceManager(onStage)
                service = openBrokerService(manager, onStage)
                val status = queryBrokerStatus(service, onStage)
                val command = queryBrokerCommand(service, onStage)
                val expectedCommand = expectedBrokerCommand(onStage)
                requireTrustedServiceIdentity(pipeServerPid, status, command, expectedCommand, onStage)
            } finally {
                service?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                    WindowsSystemLibraries.advapi32.getFunction("CloseServiceHandle", Function.ALT_CONVENTION)
                        .invokeInt(arrayOf(it))
                }
                manager?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                    WindowsSystemLibraries.advapi32.getFunction("CloseServiceHandle", Function.ALT_CONVENTION)
                        .invokeInt(arrayOf(it))
                }
            }
        }

        private fun openServiceManager(onStage: (String) -> Unit): Pointer? {
            val handle = WindowsSystemLibraries.advapi32
                .getFunction("OpenSCManagerW", Function.ALT_CONVENTION)
                .invokePointer(arrayOf(Pointer.NULL, Pointer.NULL, SC_MANAGER_CONNECT))
            val opened = handle != null && Pointer.nativeValue(handle) != 0L
            val error = if (opened) 0 else Native.getLastError()
            onStage("service-identity-scm-open succeeded=$opened win32Error=$error")
            check(opened) { "Could not query installed network service (Win32 error $error)" }
            return handle
        }

        private fun openBrokerService(manager: Pointer?, onStage: (String) -> Unit): Pointer? {
            val handle = WindowsSystemLibraries.advapi32
                .getFunction("OpenServiceW", Function.ALT_CONVENTION)
                .invokePointer(arrayOf(manager, WString(SERVICE_NAME), SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS))
            val opened = handle != null && Pointer.nativeValue(handle) != 0L
            val error = if (opened) 0 else Native.getLastError()
            onStage("service-identity-scm-service-open succeeded=$opened win32Error=$error")
            check(opened) { "Could not query installed network service (Win32 error $error)" }
            return handle
        }

        private fun queryBrokerStatus(service: Pointer?, onStage: (String) -> Unit): WindowsBrokerServiceStatus {
            val status = WindowsBrokerServiceStatus()
            val bytesNeeded = Memory(Integer.BYTES.toLong())
            val queried = WindowsSystemLibraries.advapi32
                .getFunction("QueryServiceStatusEx", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(service, SC_STATUS_PROCESS_INFO, status.pointer, status.size(), bytesNeeded)) != 0
            val error = if (queried) 0 else Native.getLastError()
            onStage("service-identity-scm-status succeeded=$queried win32Error=$error")
            check(queried) { "Could not query installed network service status (Win32 error $error)" }
            status.read()
            return status
        }

        private fun queryBrokerCommand(service: Pointer?, onStage: (String) -> Unit): String {
            val requiredBytes = Memory(Integer.BYTES.toLong())
            WindowsSystemLibraries.advapi32
                .getFunction("QueryServiceConfigW", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(service, Pointer.NULL, 0, requiredBytes))
            val configSize = requiredBytes.getInt(0)
            val sizeError = Native.getLastError()
            onStage("service-identity-scm-config-size bytes=$configSize win32Error=$sizeError")
            check(configSize in 1..MAX_SERVICE_CONFIG_BYTES) {
                "Installed network service configuration size is invalid (Win32 error $sizeError)"
            }
            val configBuffer = Memory(configSize.toLong())
            val queried = WindowsSystemLibraries.advapi32
                .getFunction("QueryServiceConfigW", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(service, configBuffer, configSize, requiredBytes)) != 0
            val error = if (queried) 0 else Native.getLastError()
            onStage("service-identity-scm-config succeeded=$queried win32Error=$error")
            check(queried) { "Could not query installed network service configuration (Win32 error $error)" }
            return WindowsBrokerServiceConfig(configBuffer).also { it.read() }.binaryPath?.getWideString(0).orEmpty()
        }

        private fun expectedBrokerCommand(onStage: (String) -> Unit): String {
            val programFiles = System.getenv("ProgramFiles")
            onStage("service-identity-program-files-present=${programFiles != null}")
            checkNotNull(programFiles) { "ProgramFiles is required for the Windows network service" }
            val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
            return "\"$expected\" --windows-network-service"
        }

        private fun requireTrustedServiceIdentity(
            pipeServerPid: Int,
            status: WindowsBrokerServiceStatus,
            command: String,
            expectedCommand: String,
            onStage: (String) -> Unit,
        ) {
            val matches = isTrustedServiceIdentity(
                pipeServerPid,
                status.processId,
                status.currentState,
                command,
                expectedCommand,
            )
            onStage(
                "service-identity-scm-matches=$matches pipePid=$pipeServerPid servicePid=${status.processId} " +
                    "serviceRunning=${status.currentState == SERVICE_RUNNING}",
            )
            require(matches) { "Named-pipe server is not the running installed Ozero network service" }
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

    /** Returns false only after a well-formed, correlated broker response rejects Stop. */
    fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean = exchange(request).ok
}

internal class DefinitiveWindowsBrokerStopRejection : Exception(null, null, false, false)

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
