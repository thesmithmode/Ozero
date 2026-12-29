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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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


/** LocalSystem SCM process and named-pipe endpoint for privileged route/DNS/WFP changes. */
internal object WindowsNetworkServiceHost {
    private const val SERVICE_NAME = "OzeroNetworkBroker"
    private const val PIPE_NAME = "\\\\.\\pipe\\OzeroNetworkBroker"
    private const val PACKET_PIPE_NAME = "\\\\.\\pipe\\OzeroNetworkPacket"
    internal const val DIRECT_PIPE_PREFIX = "\\\\.\\pipe\\OzeroNetworkDirect-"
    internal const val SERVICE_STOPPED = 1
    private const val SERVICE_START_PENDING = 2
    private const val SERVICE_RUNNING = 4
    private const val SERVICE_STOP_PENDING = 3
    private const val SERVICE_ACCEPT_STOP = 1
    private const val SERVICE_ACCEPT_SHUTDOWN = 4
    private const val PIPE_ACCESS_DUPLEX = 0x3
    internal const val PIPE_WAIT = 0x0
    private const val PIPE_NOWAIT = 0x1
    private const val PIPE_REJECT_REMOTE_CLIENTS = 0x8
    internal const val ERROR_BROKEN_PIPE = 109
    internal const val ERROR_NO_DATA = 232
    internal const val ERROR_PIPE_NOT_CONNECTED = 233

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

    internal class WinApi(
        internal val nativeCalls: WindowsNetworkServiceNativeCalls = JnaWindowsNetworkServiceNativeCalls(),
        internal val programFiles: () -> String? = { System.getenv("ProgramFiles") },
        private val pipeIoOverride: WindowsNetworkServicePipeIo? = null,
        private val callbackPointer: (StdCallLibrary.StdCallCallback) -> Pointer =
            CallbackReference::getFunctionPointer,
    ) {
        internal val stopRequested = AtomicBoolean(false)

        internal val activePipeGuard = WindowsActivePipeGuard()
        private val activePipe: Pointer? get() = activePipeGuard.current
        internal val pipeIo: WindowsNetworkServicePipeIo = pipeIoOverride ?: object : WindowsNetworkServicePipeIo {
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
            startWindowsNetworkService()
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
                return WindowsPacketPipeNativeSession(this, caller, pipe)
            } catch (failure: WindowsPacketStartFailure) {
                failPacketPipeOpen(failure, pipe, failure.retained, failure.cause ?: failure)
            } catch (failure: Throwable) {
                failPacketPipeOpen(failure, pipe, null, failure)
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

internal fun win32Failure(stage: String, lastError: Int): IllegalStateException =
    IllegalStateException("Windows service stage $stage failed (Win32 error $lastError)")
