package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.installedWindowsDirectSmokeRegistry
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal interface WindowsNetworkServiceNativeCalls {
    fun kernelInt(name: String, arguments: Array<out Any?>): Int
    fun advapiInt(name: String, arguments: Array<out Any?>): Int
    fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer?
    fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer?
    fun wtsInt(name: String, arguments: Array<out Any?>): Int
    fun lastError(): Int
}

/** Narrow boundary around caller discovery, authentication, and the native pipe handle. */
internal interface WindowsNetworkServicePipeIo {
    fun activeConsoleCaller(): WindowsPipeCaller?
    fun createPipeForCaller(caller: WindowsPipeCaller): Pointer
    fun awaitClient(pipe: Pointer): Boolean
    fun clientProcessId(pipe: Pointer): Int
    fun authenticate(pipe: Pointer, caller: WindowsPipeCaller, pid: Int): WindowsPipeCaller
    fun input(pipe: Pointer): java.io.InputStream
    fun output(pipe: Pointer): java.io.OutputStream
    fun flush(pipe: Pointer)
    fun disconnect(pipe: Pointer)
    fun close(pipe: Pointer)
    fun clearActivePipe()
}

internal class JnaWindowsNetworkServiceNativeCalls : WindowsNetworkServiceNativeCalls {
    private val kernel by lazy { WindowsSystemLibraries.kernel32 }
    private val advapi by lazy { WindowsSystemLibraries.advapi32 }
    private val wts by lazy { NativeLibrary.getInstance("wtsapi32") }

    override fun kernelInt(name: String, arguments: Array<out Any?>): Int =
        kernel.getFunction(name, Function.ALT_CONVENTION).invokeInt(arguments)

    override fun advapiInt(name: String, arguments: Array<out Any?>): Int =
        advapi.getFunction(name, Function.ALT_CONVENTION).invokeInt(arguments)

    override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? =
        kernel.getFunction(name, Function.ALT_CONVENTION).invokePointer(arguments)

    override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
        advapi.getFunction(name, Function.ALT_CONVENTION).invokePointer(arguments)

    override fun wtsInt(name: String, arguments: Array<out Any?>): Int =
        wts.getFunction(name, Function.ALT_CONVENTION).invokeInt(arguments)

    override fun lastError(): Int = Native.getLastError()
}

internal object WindowsPipeReadResult {
    private const val ERROR_BROKEN_PIPE = 109
    private const val ERROR_NO_DATA = 232

    fun byteCount(readSucceeded: Boolean, bytesRead: Int, errorCode: Int): Int {
        if (readSucceeded) return bytesRead
        if (errorCode == ERROR_BROKEN_PIPE || errorCode == ERROR_NO_DATA) return 0
        throw IllegalStateException("Named-pipe read failed (Win32 error $errorCode)")
    }
}

internal object WindowsNetworkPipeCleanup {
    fun close(
        caller: WindowsPipeCaller?,
        releaseOwner: (WindowsPipeCaller) -> Unit,
        recordFailure: (String, Throwable) -> Unit,
        traceClosed: () -> Unit,
        disconnect: () -> Unit,
        closeHandle: () -> Unit,
        clearActivePipe: () -> Unit,
    ) {
        caller?.let { owner ->
            runCatching { releaseOwner(owner) }
                .onFailure { failure -> runCatching { recordFailure("DISCONNECT", failure) } }
        }
        runCatching(traceClosed)
        runCatching(disconnect)
            .onFailure { failure -> runCatching { recordFailure("PIPE_DISCONNECT", failure) } }
        runCatching(closeHandle)
            .onFailure { failure -> runCatching { recordFailure("PIPE_CLOSE", failure) } }
        clearActivePipe()
    }
}

internal class WindowsActivePipeGuard {
    private val lock = Any()

    @Volatile var current: Pointer? = null
        private set

    fun publish(pipe: Pointer) = synchronized(lock) { current = pipe }

    fun disconnectCurrent(disconnect: (Pointer) -> Unit) = synchronized(lock) {
        current?.let(disconnect)
    }

    fun close(pipe: Pointer, closeHandle: (Pointer) -> Unit) = synchronized(lock) {
        if (current == pipe) current = null
        closeHandle(pipe)
    }
}

internal class WindowsNetworkPipeInputStream(
    private val readPipe: (ByteArray, Int, Int) -> Int,
) : java.io.InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        if (length == 0) return 0
        val count = readPipe(buffer, offset, length)
        check(count in 0..length) { "Named-pipe read returned an invalid byte count" }
        return if (count == 0) -1 else count
    }
}

internal class WindowsNetworkPipeOutputStream(
    private val writePipe: (ByteArray, Int, Int) -> Int,
) : java.io.OutputStream() {
    override fun write(value: Int) = write(byteArrayOf(value.toByte()))

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
        var written = 0
        while (written < length) {
            val chunk = minOf(length - written, 16 * 1024)
            val count = writePipe(buffer, offset + written, chunk)
            check(count > 0) { "Named-pipe write made no progress" }
            check(count <= chunk) { "Named-pipe write exceeded the requested chunk" }
            written += count
        }
    }
}

internal class WindowsServiceControlCallbacks(
    private val requestStop: () -> Unit,
    private val disconnectActivePipe: () -> Unit,
    private val reportStopPending: () -> Unit,
) {
    fun handle(control: Int): Int {
        if (control == 1 || control == 5) {
            requestStop()
            disconnectActivePipe()
            reportStopPending()
        }
        return 0
    }
}

internal object WindowsServiceHandlerRegistration {
    fun register(registerHandler: () -> Pointer?, onRegistered: (Pointer) -> Unit): Boolean {
        val handle = registerHandler()
        if (handle == null || Pointer.nativeValue(handle) == 0L) return false
        onRegistered(handle)
        return true
    }
}

/** LocalSystem SCM process and named-pipe endpoint for privileged route/DNS/WFP changes. */
internal object WindowsNetworkServiceHost {
    private const val SERVICE_NAME = "OzeroNetworkBroker"
    private const val PIPE_NAME = "\\\\.\\pipe\\OzeroNetworkBroker"
    private const val PACKET_PIPE_NAME = "\\\\.\\pipe\\OzeroNetworkPacket"
    private const val DIRECT_PIPE_PREFIX = "\\\\.\\pipe\\OzeroNetworkDirect-"
    private const val SERVICE_STOPPED = 1
    private const val SERVICE_START_PENDING = 2
    private const val SERVICE_RUNNING = 4
    private const val SERVICE_STOP_PENDING = 3
    private const val ERROR_EXCEPTION_IN_SERVICE = 1064
    private const val ERROR_OPERATION_ABORTED = 995
    private const val SERVICE_ACCEPT_STOP = 1
    private const val SERVICE_ACCEPT_SHUTDOWN = 4
    private const val PIPE_ACCESS_DUPLEX = 0x3
    private const val PIPE_WAIT = 0x0
    private const val PIPE_NOWAIT = 0x1
    private const val PIPE_REJECT_REMOTE_CLIENTS = 0x8
    private const val ERROR_BROKEN_PIPE = 109
    private const val ERROR_NO_DATA = 232
    private const val ERROR_PIPE_NOT_CONNECTED = 233
    private const val ERROR_PIPE_CONNECTED = 535
    private const val ERROR_PIPE_LISTENING = 536
    private const val FATAL_IMPERSONATION_REVERT_EXIT_CODE = 70

    internal fun dispatchService(callback: Pointer, startDispatcher: (Pointer) -> Pair<Int, Int>) {
        val name = Memory((SERVICE_NAME.length + 1L) * Native.WCHAR_SIZE)
        name.setWideString(0, SERVICE_NAME)
        val table = Memory(Native.POINTER_SIZE * 4L)
        table.setPointer(0, name)
        table.setPointer(Native.POINTER_SIZE.toLong(), callback)
        table.setPointer((Native.POINTER_SIZE * 2).toLong(), Pointer.NULL)
        table.setPointer((Native.POINTER_SIZE * 3).toLong(), Pointer.NULL)
        val (result, errorCode) = startDispatcher(table)
        check(result != 0) {
            "Could not connect OzeroNetworkBroker to the Windows Service Control Manager (Win32 error $errorCode)"
        }
    }

    internal fun decodeRequestFrameBody(
        input: DataInputStream,
        frameLength: Int,
    ): WindowsNetworkBrokerProtocol.Request =
        WindowsNetworkBrokerProtocol.decodeRequest(
            WindowsNetworkBrokerProtocol.readFrameBody(input, frameLength),
        )

    fun run() {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows network service can only run on Windows"
        }
        val api = WinApi()
        api.runServiceDispatcher()
    }

    private class BrokerRequestHandler(
        private val leases: WindowsNetworkBrokerOperations,
        private val journal: WindowsNetworkServiceJournal,
        private val authenticatedCaller: WindowsPipeCaller,
        private val request: WindowsNetworkBrokerProtocol.Request,
    ) {
        private var warpFailureCode = 0

        private fun recordStartupStage(stage: WindowsWarpStartupStage) {
            val hasPendingJournalCheckpoint = warpFailureCode > 14
            val isPendingJournalFailure = stage == WindowsWarpStartupStage.FAILED_PENDING_JOURNAL
            if (stage.responseCode != 0 && !(isPendingJournalFailure && hasPendingJournalCheckpoint)) {
                warpFailureCode = stage.responseCode
            }
        }

        fun execute(): WindowsNetworkBrokerProtocol.Response {
            var tunnelInterfaceName: String? = null
            var processExitCode: Int? = null
            when (request) {
                is WindowsNetworkBrokerProtocol.Request.Start -> {
                    require(request.plan.warpTelegramRoutes.isEmpty()) { "Retired WARP scoped policy is unavailable" }
                    leases.start(authenticatedCaller, request.leaseId, request.plan)
                    null
                }
                is WindowsNetworkBrokerProtocol.Request.StartWarp -> leases.startWarp(
                    authenticatedCaller,
                    request.leaseId,
                    request.configIni,
                    request.bypassLan,
                    request.egressOnly,
                    onStartupStage = ::recordStartupStage,
                ).also { tunnelInterfaceName = it }
                is WindowsNetworkBrokerProtocol.Request.StartHev -> {
                    require(request.routePlan.warpTelegramRoutes.isEmpty()) {
                        "Retired WARP scoped policy is unavailable"
                    }
                    leases.startHev(authenticatedCaller, request)
                }
                is WindowsNetworkBrokerProtocol.Request.TransferHevToGuard ->
                    leases.transferHevToGuard(authenticatedCaller, request.leaseId)
                is WindowsNetworkBrokerProtocol.Request.StopHevGuard ->
                    leases.stopHevGuard(authenticatedCaller, request.leaseId)
                is WindowsNetworkBrokerProtocol.Request.StartPacket ->
                    leases.startPacket(authenticatedCaller, request.leaseId, request.kind)
                is WindowsNetworkBrokerProtocol.Request.StopPacket ->
                    leases.stopPacket(authenticatedCaller, request.leaseId)
                is WindowsNetworkBrokerProtocol.Request.PrepareClassifier ->
                    checkNotNull(leases.directOperations).prepare(authenticatedCaller, request.leaseId)
                is WindowsNetworkBrokerProtocol.Request.ClassifierState -> {
                    processExitCode = checkNotNull(leases.directOperations)
                        .state(authenticatedCaller, request.leaseId).wireCode
                }
                is WindowsNetworkBrokerProtocol.Request.RegisterClassifier ->
                    checkNotNull(leases.directOperations).register(
                        authenticatedCaller, request.leaseId, request.processId,
                    )
                is WindowsNetworkBrokerProtocol.Request.StopClassifier ->
                    checkNotNull(leases.directOperations).stopClassifier(authenticatedCaller, request.leaseId)
                is WindowsNetworkBrokerProtocol.Request.StartDirect ->
                    checkNotNull(leases.directOperations).start(authenticatedCaller, request)
                is WindowsNetworkBrokerProtocol.Request.StopDirect ->
                    checkNotNull(leases.directOperations).stop(authenticatedCaller, request.leaseId, request.flowId)
                is WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy ->
                    throw IllegalArgumentException("Retired WARP scoped policy is unavailable")
                is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy -> leases.detachWarpPolicy(
                    authenticatedCaller, request.leaseId, request.attachmentId,
                )
                is WindowsNetworkBrokerProtocol.Request.Stop -> leases.stop(
                    authenticatedCaller,
                    request.leaseId,
                )
                is WindowsNetworkBrokerProtocol.Request.PermitWarpFlow ->
                    throw IllegalArgumentException("Retired WARP scoped flow is unavailable")
                is WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow -> leases.releaseWarpFlow(
                    authenticatedCaller,
                    request.leaseId,
                    request.flowId,
                )
                is WindowsNetworkBrokerProtocol.Request.Health -> {
                    processExitCode = leases.hevExitCode(authenticatedCaller, request.leaseId)
                }
                is WindowsNetworkBrokerProtocol.Request.VerifyLease -> {
                    tunnelInterfaceName = leases.verifyLease(authenticatedCaller, request.leaseId, request.kind)
                }
            }
            return WindowsNetworkBrokerProtocol.Response(
                request.requestId,
                ok = true,
                tunnelInterfaceName = tunnelInterfaceName,
                processExitCode = processExitCode,
            )
        }

        fun failureResponse(failure: Throwable): WindowsNetworkBrokerProtocol.Response {
            val genericCode = when (failure) {
                is SecurityException -> 2
                is IllegalArgumentException -> {
                    if (warpFailureCode != 0) runCatching { journal.recordFailure("WARP_START", failure) }
                    2
                }
                else -> {
                    val category = if (warpFailureCode != 0) "WARP_START" else "REQUEST"
                    runCatching { journal.recordFailure(category, failure) }
                    1
                }
            }
            val warpError = request is WindowsNetworkBrokerProtocol.Request.StartWarp && warpFailureCode in 10..26
            return WindowsNetworkBrokerProtocol.Response(
                request.requestId,
                ok = false,
                errorCode = if (warpError) warpFailureCode else genericCode,
            )
        }
    }

    private fun recoverStartup(
        leases: WindowsNetworkLeaseService,
        journal: WindowsNetworkServiceJournal,
        recoverHev: () -> Unit,
        recoverWarp: () -> Unit,
        recoverNetwork: () -> Unit,
        retryDelay: () -> Unit,
        reportStatus: (Int, Int, Int, Int) -> Unit,
    ): Boolean {
        try {
            WindowsNetworkServiceStartupRecovery(retryDelay = retryDelay).recover(
                recover = { recoverStartupStages(leases, journal, recoverHev, recoverWarp, recoverNetwork) },
                onFailure = { failure ->
                    runCatching { journal.recordFailure("RECOVERY", failure) }
                },
            )
        } catch (failure: InterruptedException) {
            reportStartupFailure(journal, failure, ERROR_OPERATION_ABORTED, reportStatus)
            Thread.currentThread().interrupt()
            return false
        } catch (failure: Throwable) {
            reportStartupFailure(journal, failure, ERROR_EXCEPTION_IN_SERVICE, reportStatus)
            return false
        }
        return true
    }

    private fun reportStartupFailure(
        journal: WindowsNetworkServiceJournal,
        failure: Throwable,
        exitCode: Int,
        reportStatus: (Int, Int, Int, Int) -> Unit,
    ) {
        runCatching { journal.recordFailure("STARTUP", failure) }
        // Keep protected state for the next service start.
        reportStatus(SERVICE_STOPPED, 0, 0, exitCode)
    }

    private fun recoverStartupStages(
        leases: WindowsNetworkLeaseService,
        journal: WindowsNetworkServiceJournal,
        recoverHev: () -> Unit,
        recoverWarp: () -> Unit,
        recoverNetwork: () -> Unit,
    ) {
        leases.recoverBeforeAcceptingClients(
            recoverHevProcesses = {
                runRecoveryStep(journal, "HEV_RECOVERY_BEGIN", "HEV_RECOVERY_COMPLETE", recoverHev)
            },
            recoverWarpTunnel = {
                runRecoveryStep(journal, "WARP_RECOVERY_BEGIN", "WARP_RECOVERY_COMPLETE", recoverWarp)
            },
            recoverNetworkState = {
                runRecoveryStep(journal, "NETWORK_RECOVERY_BEGIN", "NETWORK_RECOVERY_COMPLETE", recoverNetwork)
            },
        )
    }

    private fun runRecoveryStep(
        journal: WindowsNetworkServiceJournal,
        begin: String,
        complete: String,
        action: () -> Unit,
    ) {
        runCatching { journal.recordStartupStage(begin) }
        action()
        runCatching { journal.recordStartupStage(complete) }
    }

    internal class WinApi(
        internal val nativeCalls: WindowsNetworkServiceNativeCalls = JnaWindowsNetworkServiceNativeCalls(),
        private val programFiles: () -> String? = { System.getenv("ProgramFiles") },
        private val pipeIoOverride: WindowsNetworkServicePipeIo? = null,
        private val callbackPointer: (StdCallLibrary.StdCallCallback) -> Pointer =
            CallbackReference::getFunctionPointer,
    ) {
        private val stopRequested = AtomicBoolean(false)

        private val activePipeGuard = WindowsActivePipeGuard()
        private val activePipe: Pointer? get() = activePipeGuard.current
        private val pipeIo: WindowsNetworkServicePipeIo = pipeIoOverride ?: object : WindowsNetworkServicePipeIo {
            override fun activeConsoleCaller() = this@WinApi.activeConsoleCaller()
            override fun createPipeForCaller(caller: WindowsPipeCaller): Pointer =
                createNamedPipeForCaller(caller, PIPE_NAME)
            override fun awaitClient(pipe: Pointer) = awaitPipeClient(pipe)
            override fun clientProcessId(pipe: Pointer) = namedPipeClientProcessId(pipe)
            override fun authenticate(pipe: Pointer, caller: WindowsPipeCaller, pid: Int) =
                authenticateCaller(pipe, caller, pid)
            override fun input(pipe: Pointer) = pipeInputStream(pipe)
            override fun output(pipe: Pointer) = pipeOutputStream(pipe)
            override fun flush(pipe: Pointer) {
                nativeCalls.kernelInt("FlushFileBuffers", arrayOf(pipe))
            }
            override fun disconnect(pipe: Pointer) {
                nativeCalls.kernelInt("DisconnectNamedPipe", arrayOf(pipe))
            }
            override fun close(pipe: Pointer) {
                nativeCalls.kernelInt("CloseHandle", arrayOf(pipe))
            }
            override fun clearActivePipe() {
                // The guard clears the published handle before it is closed.
            }
        }
        private val dispatcher = ServiceMain { runService() }
        private val serviceControl = WindowsServiceControlCallbacks(
            requestStop = { stopRequested.set(true) },
            disconnectActivePipe = {
                activePipeGuard.disconnectCurrent {
                    nativeCalls.kernelInt("DisconnectNamedPipe", arrayOf(it))
                }
            },
            reportStopPending = { serviceStatus(SERVICE_STOP_PENDING, 0, 30_000) },
        )
        private val controlHandler = ControlHandler(serviceControl::handle)
        internal var statusHandle: Pointer? = null

        internal fun handshakeCancelled(pipe: Pointer? = activePipe): Boolean {
            if (stopRequested.get() || pipe == null) return true
            if (nativeCalls.kernelInt("PeekNamedPipe", arrayOf(pipe, null, 0, null, null, null)) != 0) return false
            return when (nativeCalls.lastError()) {
                ERROR_BROKEN_PIPE, ERROR_NO_DATA, ERROR_PIPE_NOT_CONNECTED -> true
                else -> false
            }
        }

        internal fun requestStop() {
            stopRequested.set(true)
        }

        internal fun runServiceDispatcher() {
            dispatchService(callbackPointer(dispatcher)) { table ->
                val result = nativeCalls.advapiInt("StartServiceCtrlDispatcherW", arrayOf(table))
                result to if (result == 0) nativeCalls.lastError() else 0
            }
        }

        private fun runService() {
            val name = Memory((SERVICE_NAME.length + 1L) * Native.WCHAR_SIZE)
            name.setWideString(0, SERVICE_NAME)
            val registered = WindowsServiceHandlerRegistration.register(
                registerHandler = {
                    nativeCalls.advapiPointer(
                        "RegisterServiceCtrlHandlerExW",
                        arrayOf(name, callbackPointer(controlHandler), Pointer.NULL),
                    )
                },
                onRegistered = { handle -> statusHandle = handle },
            )
            if (!registered) return
            serviceStatus(SERVICE_START_PENDING, 0, 30_000)
            val journal = WindowsNetworkServiceJournal()
            runCatching { journal.beginHealthRpcTrace() }
            runCatching { journal.recordStartupStage("SERVICE_STARTING") }
            val configurator = WindowsRouteConfigurator(journal)
            val warpBackend = WindowsWarpTunnelServiceBackend(
                handshake = WindowsWarpHandshake(cancelled = { handshakeCancelled() }),
            )
            val hevBackend = WindowsHevTunnelServiceBackend(
                onNativeFailure = { failure -> journal.recordFailure("HEV_NATIVE", failure) },
            )
            lateinit var packetRegistry: WindowsPacketLeaseRegistry
            val packetBackend = WindowsPacketTunnelServiceBackend(
                stage = { id -> hevBackend.stagePacketWintun(id) { journal.recordStartupStage(it.name) } },
                listen = { caller, leaseId, device ->
                    WindowsPacketListener(
                        caller, leaseId, device,
                        openPipe = { openPacketPipe(caller) },
                        requireOwner = { owner, id -> packetRegistry.requireOwner(owner, id) },
                    ).also { it.start() }
                },
                onStage = { journal.recordStartupStage(it.name) },
            )
            packetRegistry = WindowsPacketLeaseRegistry(packetBackend)
            val classifierStager = hevBackend.classifierRuntimeStager()
            val classifierRegistry = WindowsDirectClassifierRegistry(
                stage = classifierStager::stage,
                register = WindowsDirectClassifierIdentity()::register,
                recordFailure = journal::recordFailure,
            )
            val leases = WindowsNetworkLeaseService(
                configurator,
                journal,
                warpJournal = journal,
                warpBackend = warpBackend,
                hevBackend = hevBackend,
                packetRegistry = packetRegistry,
                classifierRegistry = classifierRegistry,
                directRegistry = installedWindowsDirectSmokeRegistry { caller, id ->
                    openPacketPipe(caller, DIRECT_PIPE_PREFIX + id)
                },
            )
            runServiceLoop(
                leases,
                journal,
                recoverHev = {
                    classifierStager.recover()
                    hevBackend.recoverBeforeNetworkRestoration()
                },
                recoverWarp = { journal.recoverWarpTunnel(warpBackend) },
                recoverNetwork = configurator::recoverServiceNetworkState,
                acceptClient = { serveOnePipe(leases, journal) },
            )
        }

        internal fun runServiceLoop(
            leases: WindowsNetworkLeaseService,
            journal: WindowsNetworkServiceJournal,
            recoverHev: () -> Unit,
            recoverWarp: () -> Unit,
            recoverNetwork: () -> Unit,
            acceptClient: () -> Unit,
            retryDelay: () -> Unit = { Thread.sleep(1_000) },
        ) {
            val startupRecovered = recoverStartup(
                leases, journal, recoverHev, recoverWarp, recoverNetwork, retryDelay, ::serviceStatus,
            )
            if (!startupRecovered) return
            while (true) {
                serviceStatus(SERVICE_RUNNING, SERVICE_ACCEPT_STOP or SERVICE_ACCEPT_SHUTDOWN, 0)
                while (!stopRequested.get()) {
                    try {
                        // A disconnected owner with failed cleanup is retried before a new pipe is exposed.
                        leases.retryDisconnectedOwnerCleanup()
                        acceptClient()
                    } catch (failure: Throwable) {
                        // Reject the failed connection and retain the service-owned lease state.
                        runCatching { journal.recordFailure("PIPE", failure) }
                        retryDelay()
                    }
                }
                serviceStatus(SERVICE_STOP_PENDING, 0, 30_000)
                try {
                    leases.stopForServiceShutdown()
                    serviceStatus(SERVICE_STOPPED, 0, 0)
                    return
                } catch (failure: Throwable) {
                    // Keep the owner process and persistent kill switch alive; allow another cleanup retry.
                    runCatching { journal.recordFailure("SHUTDOWN", failure) }
                    stopRequested.set(false)
                }
                retryDelay()
            }
        }

        internal fun serviceStatus(state: Int, acceptedControls: Int, waitHint: Int, exitCode: Int = 0) {
            val handle = statusHandle ?: return
            val status = Memory(28)
            status.setInt(0, 0x10) // SERVICE_WIN32_OWN_PROCESS
            status.setInt(4, state)
            status.setInt(8, acceptedControls)
            status.setInt(12, exitCode)
            status.setInt(16, 0)
            status.setInt(20, 0)
            status.setInt(24, waitHint)
            nativeCalls.advapiInt("SetServiceStatus", arrayOf(handle, status))
        }

        /** Creates the endpoint and releases its temporary security descriptor on every outcome. */
        internal fun createPipe(descriptor: Pointer, attributes: Memory, pipeName: String = PIPE_NAME): Pointer {
            val packetPipe = pipeName != PIPE_NAME
            val pipe = try {
                nativeCalls.kernelPointer(
                    "CreateNamedPipeW",
                    arrayOf(
                        WString(pipeName),
                        PIPE_ACCESS_DUPLEX or if (packetPipe) 0x40000000 else 0,
                        PIPE_REJECT_REMOTE_CLIENTS or if (packetPipe) PIPE_WAIT else PIPE_NOWAIT,
                        1, WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 4,
                        WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 4, 0, attributes,
                    ),
                )
            } finally {
                nativeCalls.kernelPointer("LocalFree", arrayOf(descriptor))
            }
            check(pipe != null && Pointer.nativeValue(pipe) != -1L) { "Could not create the local broker pipe" }
            return pipe
        }

        internal fun openPacketPipe(
            caller: WindowsPipeCaller,
            pipeName: String = PACKET_PIPE_NAME,
        ): WindowsPacketPipeSession {
            val pipe = createNamedPipeForCaller(caller, pipeName)
            try {
                return PacketPipeSession(caller, pipe)
            } catch (failure: WindowsPacketStartFailure) {
                failPacketPipeOpen(failure, pipe, failure.retained, failure.cause ?: failure)
            } catch (failure: Throwable) {
                failPacketPipeOpen(failure, pipe, null, failure)
            }
        }

        private inner class PacketPipeSession(
            private val expected: WindowsPipeCaller,
            private val pipe: Pointer,
        ) : WindowsPacketPipeSession {
            private var aborted = false
            private var closed = false
            private val io = WindowsOverlappedPacketIo(pipe, nativeCalls)
            private val input = DataInputStream(io.input)
            private val output = DataOutputStream(io.output)

            override val channel = object : WindowsPacketChannel {
                override val input = this@PacketPipeSession.input
                override val output = this@PacketPipeSession.output
                override fun close() = abort()
            }

            override fun accept(cancelled: () -> Boolean): Boolean {
                if (cancelled() || stopRequested.get()) return false
                return io.connect()
            }

            override fun readLeaseId(cancelled: () -> Boolean): java.util.UUID? {
                val started = System.nanoTime()
                val bytes = ByteArray(16)
                var received = 0
                while (!cancelled() && !stopRequested.get()) {
                    val remaining = java.util.concurrent.TimeUnit.SECONDS.toNanos(5) - (System.nanoTime() - started)
                    if (remaining <= 0) return null
                    val timeout = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
                    val count = try {
                        io.read(bytes, received, bytes.size - received, timeout)
                    } catch (_: java.net.SocketTimeoutException) {
                        return null
                    }
                    if (count < 0) return null
                    received += count
                    if (received == bytes.size) {
                        val buffer = java.nio.ByteBuffer.wrap(bytes)
                        return java.util.UUID(buffer.long, buffer.long)
                    }
                }
                return null
            }

            override fun authenticate(): WindowsPipeCaller {
                val pid = namedPipeClientProcessId(pipe)
                require(pid == expected.processId) { "Packet pipe process does not own the control lease" }
                return authenticateCaller(pipe, expected, pid)
            }

            @Synchronized
            override fun abort() {
                if (aborted || closed) return
                io.cancel()
                val disconnected = nativeCalls.kernelInt("DisconnectNamedPipe", arrayOf(pipe)) != 0
                val disconnectError = if (disconnected) 0 else nativeCalls.lastError()
                val alreadyDisconnected = disconnectError in setOf(
                    ERROR_PIPE_NOT_CONNECTED, ERROR_NO_DATA, ERROR_BROKEN_PIPE,
                )
                check(disconnected || alreadyDisconnected) {
                    "Could not disconnect packet pipe"
                }
                aborted = true
            }

            @Synchronized
            override fun close() {
                if (closed) return
                abort()
                io.close()
                check(nativeCalls.kernelInt("CloseHandle", arrayOf(pipe)) != 0) { "Could not close packet pipe" }
                closed = true
            }
        }

        internal fun serveOnePipe(leases: WindowsNetworkBrokerOperations, journal: WindowsNetworkServiceJournal) {
            val connectionId = java.util.UUID.randomUUID()
            var clientProcessId: Int? = null
            var requestId: java.util.UUID? = null
            fun trace(stage: String, request: java.util.UUID? = requestId) {
                runCatching { journal.recordHealthRpcTrace(connectionId, clientProcessId, request, stage) }
            }
            trace("caller-discovery-entered")
            val allowedCaller = pipeIo.activeConsoleCaller() ?: run {
                trace("caller-discovery-missing")
                Thread.sleep(1_000)
                return
            }
            trace("caller-discovery-complete")
            trace("pipe-create-entered")
            val pipe = pipeIo.createPipeForCaller(allowedCaller)
            activePipeGuard.publish(pipe)
            trace("pipe-created")
            var caller: WindowsPipeCaller? = null
            try {
                if (!pipeIo.awaitClient(pipe) || stopRequested.get()) return
                trace("client-connected")
                val authenticatedProcessId = pipeIo.clientProcessId(pipe)
                clientProcessId = authenticatedProcessId
                trace("client-process-identified")
                trace("blocking-mode-reset-entered")
                val pipeMode = Memory(4)
                pipeMode.setInt(0, PIPE_WAIT)
                check(
                    nativeCalls.kernelInt(
                        "SetNamedPipeHandleState",
                        arrayOf(pipe, pipeMode, Pointer.NULL, Pointer.NULL),
                    ) != 0
                ) { "Could not restore blocking mode on the connected broker pipe" }
                trace("blocking-mode-reset-complete")
                val input = DataInputStream(pipeIo.input(pipe))
                val output = DataOutputStream(pipeIo.output(pipe))
                while (true) {
                    requestId = null
                    trace("frame-length-read-entered")
                    val frameLength = WindowsNetworkBrokerProtocol.readFrameLength(input)
                    trace("authentication-entered")
                    val authenticatedCaller = pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)
                    trace("authentication-complete")
                    if (caller == null) caller = authenticatedCaller
                    require(caller == authenticatedCaller) {
                        "Named-pipe caller identity changed during the connection"
                    }
                    trace("frame-read-entered")
                    val request = decodeRequestFrameBody(input, frameLength)
                    requestId = request.requestId
                    fun traceHealth(stage: String) {
                        if (request is WindowsNetworkBrokerProtocol.Request.Health) trace(stage)
                    }
                    traceHealth("health-request-decoded")
                    traceHealth("request-handler-entered")
                    val handler = BrokerRequestHandler(leases, journal, authenticatedCaller, request)
                    val response = try {
                        handler.execute()
                    } catch (failure: Throwable) {
                        traceHealth("request-handler-failed")
                        handler.failureResponse(failure)
                    }
                    traceHealth("request-handler-complete")
                    traceHealth("response-write-entered")
                    WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(response))
                    traceHealth("response-written")
                    traceHealth("response-flush-entered")
                    pipeIo.flush(pipe)
                    traceHealth("response-flush-complete")
                }
            } catch (_: IOException) {
                // EOF releases the service-owned lease associated with this process identity.
            } finally {
                WindowsNetworkPipeCleanup.close(
                    caller = caller,
                    releaseOwner = leases::releaseAfterPipeDisconnect,
                    recordFailure = journal::recordFailure,
                    traceClosed = { trace("pipe-closed") },
                    disconnect = { pipeIo.disconnect(pipe) },
                    closeHandle = { activePipeGuard.close(pipe, pipeIo::close) },
                    clearActivePipe = pipeIo::clearActivePipe,
                )
            }
        }

        internal fun awaitPipeClient(pipe: Pointer): Boolean {
            while (!stopRequested.get()) {
                val connected = nativeCalls.kernelInt("ConnectNamedPipe", arrayOf(pipe, Pointer.NULL)) != 0
                if (connected) return true
                when (nativeCalls.lastError()) {
                    ERROR_PIPE_CONNECTED -> return true
                    ERROR_PIPE_LISTENING -> Thread.sleep(50)
                    else -> return false
                }
            }
            return false
        }

        internal fun activeConsoleCaller(): WindowsPipeCaller? {
            val sessionId = nativeCalls.kernelInt("WTSGetActiveConsoleSessionId", emptyArray())
            if (sessionId == -1) return null
            val tokenOut = Memory(Native.POINTER_SIZE.toLong())
            check(nativeCalls.wtsInt("WTSQueryUserToken", arrayOf(sessionId, tokenOut)) != 0) {
                "Could not identify the active local Windows user"
            }
            val token = tokenOut.getPointer(0)
            try {
                val info = Memory(2048)
                val returned = Memory(4)
                check(nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 1, info, 2048, returned)) != 0) {
                    "Could not read the active local Windows user"
                }
                return WindowsPipeCaller(
                    userSid = sidToString(info.getPointer(0)),
                    sessionId = sessionId,
                    processId = 1,
                    local = true,
                )
            } finally {
                nativeCalls.kernelInt("CloseHandle", arrayOf(token))
            }
        }

        internal fun namedPipeClientProcessId(pipe: Pointer): Int {
            val processId = Memory(4)
            requireWin32Success(
                "named-pipe-client-process-id",
                nativeCalls.kernelInt("GetNamedPipeClientProcessId", arrayOf(pipe, processId)),
            )
            return processId.getInt(0)
        }

        internal fun authenticateCaller(
            pipe: Pointer,
            allowedCaller: WindowsPipeCaller,
            pid: Int,
        ): WindowsPipeCaller {
            val session = Memory(4)
            requireWin32Success(
                "process-id-to-session-id",
                nativeCalls.kernelInt("ProcessIdToSessionId", arrayOf(pid, session)),
            )
            requireWin32Success(
                "impersonate-named-pipe-client",
                nativeCalls.advapiInt("ImpersonateNamedPipeClient", arrayOf(pipe)),
            )
            val authentication = runCatching {
                val tokenOut = Memory(Native.POINTER_SIZE.toLong())
                val currentThread = checkNotNull(nativeCalls.kernelPointer("GetCurrentThread", emptyArray())) {
                    "Could not identify current Windows service thread"
                }
                requireWin32Success(
                    "open-thread-token",
                    nativeCalls.advapiInt("OpenThreadToken", arrayOf(currentThread, 0x0008, 1, tokenOut)),
                )
                val token = tokenOut.getPointer(0)
                try {
                    val tokenInfo = Memory(2048)
                    val returned = Memory(4)
                    requireWin32Success(
                        "get-caller-token-user",
                        nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 1, tokenInfo, 2048, returned)),
                    )
                    val sid = tokenInfo.getPointer(0)
                    val sidText = sidToString(sid)
                    val tokenSession = Memory(4)
                    requireWin32Success(
                        "get-caller-token-session",
                        nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 12, tokenSession, 4, returned)),
                    )
                    require(tokenSession.getInt(0) == session.getInt(0)) {
                        "Named-pipe caller process and token sessions do not match"
                    }
                    require(
                        sidText == allowedCaller.userSid && session.getInt(0) == allowedCaller.sessionId,
                    ) { "Named-pipe caller is outside the active local user session" }
                    require(isInteractiveToken(token)) { "Named-pipe caller is not an interactive user" }
                    val process = nativeCalls.kernelPointer("OpenProcess", arrayOf(0x1000, 0, pid))
                    if (process == null || Pointer.nativeValue(process) == 0L) {
                        throw win32Failure("open-caller-process", nativeCalls.lastError())
                    }
                    val processCreationTime = try {
                        verifyInstalledUiProcess(process)
                        val created = Memory(8)
                        requireWin32Success(
                            "get-caller-process-times",
                            nativeCalls.kernelInt(
                                "GetProcessTimes", arrayOf(process, created, Memory(8), Memory(8), Memory(8)),
                            ),
                        )
                        created.getLong(0)
                    } finally {
                        nativeCalls.kernelInt("CloseHandle", arrayOf(process))
                    }
                    WindowsPipeCaller(
                        sidText, session.getInt(0), pid, local = true,
                        processCreationTime100ns = processCreationTime,
                    ).also {
                        it.requireInteractiveLocal()
                    }
                } finally {
                    nativeCalls.kernelInt("CloseHandle", arrayOf(token))
                }
            }
            val reverted = nativeCalls.advapiInt("RevertToSelf", emptyArray())
            if (reverted == 0) {
                Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)
            }
            return authentication.getOrThrow()
        }

        private fun sidToString(sid: Pointer): String {
            val sidTextOut = Memory(Native.POINTER_SIZE.toLong())
            requireWin32Success(
                "convert-caller-sid",
                nativeCalls.advapiInt("ConvertSidToStringSidW", arrayOf(sid, sidTextOut)),
            )
            val sidTextPointer = sidTextOut.getPointer(0)
            return try {
                sidTextPointer.getWideString(0)
            } finally {
                nativeCalls.kernelPointer("LocalFree", arrayOf(sidTextPointer))
            }
        }

        private fun isInteractiveToken(token: Pointer): Boolean {
            val groupSidOut = Memory(Native.POINTER_SIZE.toLong())
            val interactiveSid = Memory(("S-1-5-4".length + 1L) * Native.WCHAR_SIZE)
            interactiveSid.setWideString(0, "S-1-5-4")
            requireWin32Success(
                "convert-interactive-sid",
                nativeCalls.advapiInt("ConvertStringSidToSidW", arrayOf(interactiveSid, groupSidOut)),
            )
            val sid = groupSidOut.getPointer(0)
            try {
                val member = Memory(4)
                requireWin32Success(
                    "check-interactive-token-membership",
                    nativeCalls.advapiInt("CheckTokenMembership", arrayOf(token, sid, member)),
                )
                return member.getInt(0) != 0
            } finally {
                nativeCalls.kernelPointer("LocalFree", arrayOf(sid))
            }
        }

        internal fun verifyInstalledUiProcess(process: Pointer) {
            val path = Memory(32 * 1024L)
            val chars = Memory(4).also { it.setInt(0, 16 * 1024) }
            requireWin32Success(
                "query-caller-image-name",
                nativeCalls.kernelInt("QueryFullProcessImageNameW", arrayOf(process, 0, path, chars)),
            )
            val actual = path.getWideString(0).replace('/', '\\')
            val programFiles = programFiles()
                ?: throw IllegalStateException("ProgramFiles is required for the Windows network service")
            val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
            require(actual.equals(expected, ignoreCase = true)) {
                "Named-pipe caller is not the installed Ozero desktop application"
            }
        }

        internal fun read(pipe: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            val succeeded = nativeCalls.kernelInt("ReadFile", arrayOf(pipe, memory, length, count, Pointer.NULL)) != 0
            val errorCode = if (succeeded) 0 else nativeCalls.lastError()
            return WindowsPipeReadResult.byteCount(succeeded, count.getInt(0), errorCode)
        }

        internal fun requireWin32Success(stage: String, result: Int) {
            if (result == 0) throw win32Failure(stage, nativeCalls.lastError())
        }

        internal fun write(pipe: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(nativeCalls.kernelInt("WriteFile", arrayOf(pipe, memory, length, count, Pointer.NULL)) != 0) {
                "Named-pipe write failed"
            }
            return count.getInt(0)
        }

        internal class ServiceMain(private val body: () -> Unit) : StdCallLibrary.StdCallCallback {
            fun invoke(argc: Int, argv: Pointer) = body()
        }

        internal class ControlHandler(private val body: (Int) -> Int) : StdCallLibrary.StdCallCallback {
            fun invoke(control: Int, eventType: Int, eventData: Pointer?, context: Pointer?): Int = body(control)
        }
    }

    private fun WinApi.failPacketPipeOpen(
        failure: Throwable,
        pipe: Pointer,
        pending: AutoCloseable?,
        cause: Throwable,
    ): Nothing {
        val cleanup = AutoCloseable {
            pending?.close()
            check(nativeCalls.kernelInt("CloseHandle", arrayOf(pipe)) != 0) { "Could not close packet pipe" }
        }
        try {
            cleanup.close()
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
            throw WindowsPacketListenerStartFailure(cleanup, failure)
        }
        throw cause
    }

    private fun WinApi.createNamedPipeForCaller(caller: WindowsPipeCaller, pipeName: String): Pointer {
        caller.requireInteractiveLocal()
        val directId = pipeName.removePrefix(DIRECT_PIPE_PREFIX)
        val directPipe = pipeName.startsWith(DIRECT_PIPE_PREFIX) &&
            runCatching { UUID.fromString(directId).toString() == directId }.getOrDefault(false)
        require(pipeName == PIPE_NAME || pipeName == PACKET_PIPE_NAME || directPipe) { "Unsupported service pipe" }
        val descriptorOut = Memory(Native.POINTER_SIZE.toLong())
        val pipeSddl = "D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;${caller.userSid})"
        val sddl = Memory((pipeSddl.length + 1L) * Native.WCHAR_SIZE)
        sddl.setWideString(0, pipeSddl)
        check(
            nativeCalls.advapiInt(
                "ConvertStringSecurityDescriptorToSecurityDescriptorW",
                arrayOf(sddl, 1, descriptorOut, Pointer.NULL),
            ) != 0
        ) { "Could not create the local interactive pipe security descriptor" }
        val descriptor = descriptorOut.getPointer(0)
        val layout = WindowsProcessLayout(Native.POINTER_SIZE)
        val attributes = Memory(layout.securitySize)
        attributes.clear()
        attributes.setInt(0, attributes.size().toInt())
        attributes.setPointer(layout.descriptorOffset, descriptor)
        attributes.setInt(layout.inheritOffset, 0)
        return createPipe(descriptor, attributes, pipeName)
    }

    private fun WinApi.pipeInputStream(pipe: Pointer): WindowsNetworkPipeInputStream =
        WindowsNetworkPipeInputStream { buffer, offset, length ->
            val memory = Memory(length.toLong())
            val count = read(pipe, memory, length)
            if (count > 0) memory.read(0, buffer, offset, count)
            count
        }

    private fun WinApi.pipeOutputStream(pipe: Pointer): WindowsNetworkPipeOutputStream =
        WindowsNetworkPipeOutputStream { buffer, offset, length ->
            val memory = Memory(length.toLong())
            memory.write(0, buffer, offset, length)
            write(pipe, memory, length)
        }
}

internal class WindowsNetworkServiceStartupRecovery(
    // Each of the three recovery stages may fail once before a final successful pass.
    private val maxAttempts: Int = 4,
    private val retryDelay: () -> Unit = { Thread.sleep(1_000) },
) {
    init {
        require(maxAttempts > 0)
    }

    fun recover(recover: () -> Unit, onFailure: (Throwable) -> Unit) {
        for (attempt in 1..maxAttempts) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Startup recovery interrupted")
            try {
                recover()
                return
            } catch (failure: InterruptedException) {
                throw failure
            } catch (failure: Throwable) {
                onFailure(failure)
                if (attempt == maxAttempts) throw failure
                retryDelay()
            }
        }
    }
}

private fun win32Failure(stage: String, lastError: Int): IllegalStateException =
    IllegalStateException("Windows service stage $stage failed (Win32 error $lastError)")
