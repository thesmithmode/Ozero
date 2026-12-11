package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal object WindowsPipeReadResult {
    private const val ERROR_BROKEN_PIPE = 109
    private const val ERROR_NO_DATA = 232

    fun byteCount(readSucceeded: Boolean, bytesRead: Int, errorCode: Int): Int {
        if (readSucceeded) return bytesRead
        if (errorCode == ERROR_BROKEN_PIPE || errorCode == ERROR_NO_DATA) return 0
        throw IllegalStateException("Named-pipe read failed (Win32 error $errorCode)")
    }
}

/** LocalSystem SCM process and named-pipe endpoint for privileged route/DNS/WFP changes. */
internal object WindowsNetworkServiceHost {
    private const val SERVICE_NAME = "OzeroNetworkBroker"
    private const val PIPE_NAME = "\\\\.\\pipe\\OzeroNetworkBroker"
    private const val SERVICE_STOPPED = 1
    private const val SERVICE_START_PENDING = 2
    private const val SERVICE_RUNNING = 4
    private const val SERVICE_STOP_PENDING = 3
    private const val SERVICE_ACCEPT_STOP = 1
    private const val SERVICE_ACCEPT_SHUTDOWN = 4
    private const val SERVICE_CONTROL_STOP = 1
    private const val SERVICE_CONTROL_SHUTDOWN = 5
    private const val PIPE_ACCESS_DUPLEX = 0x3
    private const val PIPE_WAIT = 0x0
    private const val PIPE_NOWAIT = 0x1
    private const val PIPE_REJECT_REMOTE_CLIENTS = 0x8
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

    fun run() {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows network service can only run on Windows"
        }
        val api = WinApi()
        api.runServiceDispatcher()
    }

    private class WinApi {
        private val kernel = WindowsSystemLibraries.kernel32
        private val advapi = WindowsSystemLibraries.advapi32
        private fun k(name: String): Function = kernel.getFunction(name, Function.ALT_CONVENTION)
        private fun a(name: String): Function = advapi.getFunction(name, Function.ALT_CONVENTION)
        private val stopRequested = AtomicBoolean(false)

        @Volatile private var activePipe: Pointer? = null
        private val dispatcher = ServiceMain { runService() }
        private val controlHandler = ControlHandler { control ->
            if (control == SERVICE_CONTROL_STOP || control == SERVICE_CONTROL_SHUTDOWN) {
                stopRequested.set(true)
                activePipe?.let { k("DisconnectNamedPipe").invokeInt(arrayOf(it)) }
                serviceStatus(SERVICE_STOP_PENDING, 0, 30_000)
            }
            0
        }
        private var statusHandle: Pointer? = null

        fun runServiceDispatcher() {
            dispatchService(CallbackReference.getFunctionPointer(dispatcher)) { table ->
                val result = a("StartServiceCtrlDispatcherW").invokeInt(arrayOf(table))
                result to if (result == 0) Native.getLastError() else 0
            }
        }

        private fun runService() {
            val name = Memory((SERVICE_NAME.length + 1L) * Native.WCHAR_SIZE)
            name.setWideString(0, SERVICE_NAME)
            statusHandle = a("RegisterServiceCtrlHandlerExW")
                .invokePointer(arrayOf(name, CallbackReference.getFunctionPointer(controlHandler), Pointer.NULL))
            if (statusHandle == null || Pointer.nativeValue(statusHandle) == 0L) return
            serviceStatus(SERVICE_START_PENDING, 0, 30_000)
            val journal = WindowsNetworkServiceJournal()
            runCatching { journal.beginHealthRpcTrace() }
            runCatching { journal.recordStartupStage("SERVICE_STARTING") }
            val configurator = WindowsRouteConfigurator(journal)
            val warpBackend = WindowsWarpTunnelServiceBackend()
            val hevBackend = WindowsHevTunnelServiceBackend { failure -> journal.recordFailure("HEV_NATIVE", failure) }
            val leases = WindowsNetworkLeaseService(
                configurator,
                journal,
                warpJournal = journal,
                warpBackend = warpBackend,
                hevBackend = hevBackend,
            )
            WindowsNetworkServiceStartupRecovery().recover(
                recover = {
                    leases.recoverBeforeAcceptingClients(
                        recoverHevProcesses = {
                            runRecoveryStep(journal, "HEV_RECOVERY_BEGIN", "HEV_RECOVERY_COMPLETE") {
                                hevBackend.recoverBeforeNetworkRestoration()
                            }
                        },
                        recoverWarpTunnel = {
                            runRecoveryStep(journal, "WARP_RECOVERY_BEGIN", "WARP_RECOVERY_COMPLETE") {
                                journal.recoverWarpTunnel(warpBackend)
                            }
                        },
                        recoverNetworkState = {
                            runRecoveryStep(journal, "NETWORK_RECOVERY_BEGIN", "NETWORK_RECOVERY_COMPLETE") {
                                configurator.recoverServiceNetworkState()
                            }
                        },
                    )
                },
                onFailure = { failure ->
                    runCatching { journal.recordFailure("RECOVERY", failure) }
                },
            )
            while (true) {
                serviceStatus(SERVICE_RUNNING, SERVICE_ACCEPT_STOP or SERVICE_ACCEPT_SHUTDOWN, 0)
                while (!stopRequested.get()) {
                    try {
                        // A disconnected owner with failed cleanup is retried before a new pipe is exposed.
                        leases.retryDisconnectedOwnerCleanup()
                        serveOnePipe(leases, journal)
                    } catch (failure: Throwable) {
                        // Reject the failed connection and retain the service-owned lease state.
                        runCatching { journal.recordFailure("PIPE", failure) }
                        Thread.sleep(1_000)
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
                Thread.sleep(1_000)
            }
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

        private fun serviceStatus(state: Int, acceptedControls: Int, waitHint: Int) {
            val handle = statusHandle ?: return
            val status = Memory(28)
            status.setInt(0, 0x10) // SERVICE_WIN32_OWN_PROCESS
            status.setInt(4, state)
            status.setInt(8, acceptedControls)
            status.setInt(12, 0)
            status.setInt(16, 0)
            status.setInt(20, 0)
            status.setInt(24, waitHint)
            a("SetServiceStatus").invokeInt(arrayOf(handle, status))
        }

        private fun serveOnePipe(leases: WindowsNetworkLeaseService, journal: WindowsNetworkServiceJournal) {
            val connectionId = java.util.UUID.randomUUID()
            var clientProcessId: Int? = null
            var requestId: java.util.UUID? = null
            fun trace(stage: String, request: java.util.UUID? = requestId) {
                runCatching { journal.recordHealthRpcTrace(connectionId, clientProcessId, request, stage) }
            }
            trace("caller-discovery-entered")
            val allowedCaller = activeConsoleCaller() ?: run {
                trace("caller-discovery-missing")
                Thread.sleep(1_000)
                return
            }
            trace("caller-discovery-complete")
            val descriptorOut = Memory(Native.POINTER_SIZE.toLong())
            val pipeSddl = "D:P(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;${allowedCaller.userSid})"
            val sddl = Memory((pipeSddl.length + 1L) * Native.WCHAR_SIZE)
            sddl.setWideString(0, pipeSddl)
            check(
                a("ConvertStringSecurityDescriptorToSecurityDescriptorW")
                    .invokeInt(arrayOf(sddl, 1, descriptorOut, Pointer.NULL)) != 0
            ) {
                "Could not create the local interactive pipe security descriptor"
            }
            val descriptor = descriptorOut.getPointer(0)
            val attributes = Memory(if (Native.POINTER_SIZE == 8) 24 else 12)
            attributes.setInt(0, attributes.size().toInt())
            attributes.setPointer(if (Native.POINTER_SIZE == 8) 8 else 4, descriptor)
            attributes.setInt(if (Native.POINTER_SIZE == 8) 16 else 8, 0)
            trace("pipe-create-entered")
            val pipe = try {
                k("CreateNamedPipeW").invokePointer(
                    arrayOf(
                        WString(PIPE_NAME), PIPE_ACCESS_DUPLEX, PIPE_REJECT_REMOTE_CLIENTS or PIPE_NOWAIT,
                        1, WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 4,
                        WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 4, 0, attributes,
                    ),
                )
            } finally {
                k("LocalFree").invokePointer(arrayOf(descriptor))
            }
            check(pipe != null && Pointer.nativeValue(pipe) != -1L) { "Could not create the local broker pipe" }
            activePipe = pipe
            trace("pipe-created")
            var caller: WindowsPipeCaller? = null
            try {
                if (!awaitPipeClient(pipe) || stopRequested.get()) return
                trace("client-connected")
                val authenticatedProcessId = namedPipeClientProcessId(pipe)
                clientProcessId = authenticatedProcessId
                trace("client-process-identified")
                trace("blocking-mode-reset-entered")
                val pipeMode = Memory(4)
                pipeMode.setInt(0, PIPE_WAIT)
                check(
                    k("SetNamedPipeHandleState")
                        .invokeInt(arrayOf(pipe, pipeMode, Pointer.NULL, Pointer.NULL)) != 0
                ) { "Could not restore blocking mode on the connected broker pipe" }
                trace("blocking-mode-reset-complete")
                val input = DataInputStream(HandleInputStream(pipe, this@WinApi))
                val output = DataOutputStream(HandleOutputStream(pipe, this@WinApi))
                while (true) {
                    requestId = null
                    trace("frame-length-read-entered")
                    val frameLength = WindowsNetworkBrokerProtocol.readFrameLength(input)
                    trace("authentication-entered")
                    val authenticatedCaller = authenticateCaller(pipe, allowedCaller, authenticatedProcessId)
                    trace("authentication-complete")
                    if (caller == null) caller = authenticatedCaller
                    require(caller == authenticatedCaller) {
                        "Named-pipe caller identity changed during the connection"
                    }
                    trace("frame-read-entered")
                    val requestBytes = WindowsNetworkBrokerProtocol.readFrameBody(input, frameLength)
                    val request = WindowsNetworkBrokerProtocol.decodeRequest(requestBytes)
                    requestId = request.requestId
                    val healthRequest = request is WindowsNetworkBrokerProtocol.Request.Health
                    if (healthRequest) trace("health-request-decoded")
                    if (healthRequest) trace("request-handler-entered")
                    var warpFailureCode = 0
                    fun failureCode(genericCode: Int) =
                        if (request is WindowsNetworkBrokerProtocol.Request.StartWarp && warpFailureCode in 10..26) {
                            warpFailureCode
                        } else {
                            genericCode
                        }
                    val response = try {
                        var tunnelInterfaceName: String? = null
                        var processExitCode: Int? = null
                        when (request) {
                            is WindowsNetworkBrokerProtocol.Request.Start -> {
                                leases.start(authenticatedCaller, request.leaseId, request.plan)
                                null
                            }
                            is WindowsNetworkBrokerProtocol.Request.StartWarp -> leases.startWarp(
                                authenticatedCaller,
                                request.leaseId,
                                request.configIni,
                                request.bypassLan,
                                request.egressOnly,
                                onStartupStage = { stage ->
                                    val hasPendingJournalCheckpoint = warpFailureCode > 14
                                    val isPendingJournalFailure =
                                        stage == WindowsWarpStartupStage.FAILED_PENDING_JOURNAL
                                    if (stage.responseCode != 0 &&
                                        !(isPendingJournalFailure && hasPendingJournalCheckpoint)
                                    ) {
                                        warpFailureCode = stage.responseCode
                                    }
                                },
                            ).also { tunnelInterfaceName = it }
                            is WindowsNetworkBrokerProtocol.Request.StartHev -> leases.startHev(
                                authenticatedCaller,
                                request,
                            )
                            is WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy -> leases.attachWarpPolicy(
                                authenticatedCaller, request.leaseId, request.attachmentId, request.plan,
                            )
                            is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy -> leases.detachWarpPolicy(
                                authenticatedCaller, request.leaseId, request.attachmentId,
                            )
                            is WindowsNetworkBrokerProtocol.Request.Stop -> leases.stop(
                                authenticatedCaller,
                                request.leaseId,
                            )
                            is WindowsNetworkBrokerProtocol.Request.PermitWarpFlow -> leases.permitWarpFlow(
                                authenticatedCaller,
                                request.leaseId,
                                request.flowId,
                                request.interfaceName,
                                request.interfaceIndex,
                                request.localAddress,
                                request.localPort,
                                request.remoteAddress,
                            )
                            is WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow -> leases.releaseWarpFlow(
                                authenticatedCaller,
                                request.leaseId,
                                request.flowId,
                            )
                            is WindowsNetworkBrokerProtocol.Request.Health -> {
                                processExitCode = leases.hevExitCode(authenticatedCaller, request.leaseId)
                            }
                        }
                        WindowsNetworkBrokerProtocol.Response(
                            request.requestId,
                            ok = true,
                            tunnelInterfaceName = tunnelInterfaceName,
                            processExitCode = processExitCode,
                        )
                    } catch (_: SecurityException) {
                        if (healthRequest) trace("request-handler-failed")
                        WindowsNetworkBrokerProtocol.Response(
                            request.requestId,
                            ok = false,
                            errorCode = failureCode(2),
                        )
                    } catch (failure: IllegalArgumentException) {
                        if (healthRequest) trace("request-handler-failed")
                        if (warpFailureCode != 0) runCatching { journal.recordFailure("WARP_START", failure) }
                        WindowsNetworkBrokerProtocol.Response(
                            request.requestId,
                            ok = false,
                            errorCode = failureCode(2),
                        )
                    } catch (failure: Throwable) {
                        if (healthRequest) trace("request-handler-failed")
                        val category = if (warpFailureCode != 0) "WARP_START" else "REQUEST"
                        runCatching { journal.recordFailure(category, failure) }
                        WindowsNetworkBrokerProtocol.Response(
                            request.requestId,
                            ok = false,
                            errorCode = failureCode(1),
                        )
                    }
                    if (healthRequest) trace("request-handler-complete")
                    if (healthRequest) trace("response-write-entered")
                    WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(response))
                    if (healthRequest) trace("response-written")
                    if (healthRequest) trace("response-flush-entered")
                    k("FlushFileBuffers").invokeInt(arrayOf(pipe))
                    if (healthRequest) trace("response-flush-complete")
                }
            } catch (_: IOException) {
                // EOF releases the service-owned lease associated with this process identity.
            } finally {
                caller?.let { owner ->
                    runCatching { leases.releaseAfterPipeDisconnect(owner) }
                        .onFailure { failure -> runCatching { journal.recordFailure("DISCONNECT", failure) } }
                }
                trace("pipe-closed")
                k("DisconnectNamedPipe").invokeInt(arrayOf(pipe))
                k("CloseHandle").invokeInt(arrayOf(pipe))
                activePipe = null
            }
        }

        private fun awaitPipeClient(pipe: Pointer): Boolean {
            while (!stopRequested.get()) {
                val connected = k("ConnectNamedPipe").invokeInt(arrayOf(pipe, Pointer.NULL)) != 0
                if (connected) return true
                when (Native.getLastError()) {
                    ERROR_PIPE_CONNECTED -> return true
                    ERROR_PIPE_LISTENING -> Thread.sleep(50)
                    else -> return false
                }
            }
            return false
        }

        private fun activeConsoleCaller(): WindowsPipeCaller? {
            val sessionId = k("WTSGetActiveConsoleSessionId").invokeInt(emptyArray())
            if (sessionId == -1) return null
            val tokenOut = Memory(Native.POINTER_SIZE.toLong())
            val wts = NativeLibrary.getInstance("wtsapi32")
            check(
                wts.getFunction("WTSQueryUserToken", Function.ALT_CONVENTION)
                    .invokeInt(arrayOf(sessionId, tokenOut)) != 0,
            ) {
                "Could not identify the active local Windows user"
            }
            val token = tokenOut.getPointer(0)
            try {
                val info = Memory(2048)
                val returned = Memory(4)
                check(a("GetTokenInformation").invokeInt(arrayOf(token, 1, info, 2048, returned)) != 0) {
                    "Could not read the active local Windows user"
                }
                return WindowsPipeCaller(
                    userSid = sidToString(info.getPointer(0)),
                    sessionId = sessionId,
                    processId = 1,
                    local = true,
                )
            } finally {
                k("CloseHandle").invokeInt(arrayOf(token))
                wts.close()
            }
        }

        private fun namedPipeClientProcessId(pipe: Pointer): Int {
            val processId = Memory(4)
            requireWin32Success(
                "named-pipe-client-process-id",
                k("GetNamedPipeClientProcessId").invokeInt(arrayOf(pipe, processId)),
            )
            return processId.getInt(0)
        }

        private fun authenticateCaller(
            pipe: Pointer,
            allowedCaller: WindowsPipeCaller,
            pid: Int,
        ): WindowsPipeCaller {
            val session = Memory(4)
            requireWin32Success(
                "process-id-to-session-id",
                k("ProcessIdToSessionId").invokeInt(arrayOf(pid, session)),
            )
            requireWin32Success(
                "impersonate-named-pipe-client",
                a("ImpersonateNamedPipeClient").invokeInt(arrayOf(pipe)),
            )
            val authentication = runCatching {
                val tokenOut = Memory(Native.POINTER_SIZE.toLong())
                val currentThread = checkNotNull(k("GetCurrentThread").invokePointer(emptyArray())) {
                    "Could not identify current Windows service thread"
                }
                requireWin32Success(
                    "open-thread-token",
                    a("OpenThreadToken").invokeInt(arrayOf(currentThread, 0x0008, 1, tokenOut)),
                )
                val token = tokenOut.getPointer(0)
                try {
                    val tokenInfo = Memory(2048)
                    val returned = Memory(4)
                    requireWin32Success(
                        "get-caller-token-user",
                        a("GetTokenInformation").invokeInt(arrayOf(token, 1, tokenInfo, 2048, returned)),
                    )
                    val sid = tokenInfo.getPointer(0)
                    val sidText = sidToString(sid)
                    val tokenSession = Memory(4)
                    requireWin32Success(
                        "get-caller-token-session",
                        a("GetTokenInformation").invokeInt(arrayOf(token, 12, tokenSession, 4, returned)),
                    )
                    require(tokenSession.getInt(0) == session.getInt(0)) {
                        "Named-pipe caller process and token sessions do not match"
                    }
                    require(
                        sidText == allowedCaller.userSid && session.getInt(0) == allowedCaller.sessionId,
                    ) { "Named-pipe caller is outside the active local user session" }
                    require(isInteractiveToken(token)) { "Named-pipe caller is not an interactive user" }
                    val process = k("OpenProcess").invokePointer(arrayOf(0x1000, 0, pid))
                    if (process == null || Pointer.nativeValue(process) == 0L) {
                        throw win32Failure("open-caller-process")
                    }
                    try {
                        verifyInstalledUiProcess(process)
                    } finally {
                        k("CloseHandle").invokeInt(arrayOf(process))
                    }
                    WindowsPipeCaller(sidText, session.getInt(0), pid, local = true).also {
                        it.requireInteractiveLocal()
                    }
                } finally {
                    k("CloseHandle").invokeInt(arrayOf(token))
                }
            }
            val reverted = a("RevertToSelf").invokeInt(emptyArray())
            if (reverted == 0) {
                Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)
            }
            return authentication.getOrThrow()
        }

        private fun sidToString(sid: Pointer): String {
            val sidTextOut = Memory(Native.POINTER_SIZE.toLong())
            requireWin32Success(
                "convert-caller-sid",
                a("ConvertSidToStringSidW").invokeInt(arrayOf(sid, sidTextOut)),
            )
            val sidTextPointer = sidTextOut.getPointer(0)
            return try {
                sidTextPointer.getWideString(0)
            } finally {
                k("LocalFree").invokePointer(arrayOf(sidTextPointer))
            }
        }

        private fun isInteractiveToken(token: Pointer): Boolean {
            val groupSidOut = Memory(Native.POINTER_SIZE.toLong())
            val interactiveSid = Memory(("S-1-5-4".length + 1L) * Native.WCHAR_SIZE)
            interactiveSid.setWideString(0, "S-1-5-4")
            requireWin32Success(
                "convert-interactive-sid",
                a("ConvertStringSidToSidW").invokeInt(arrayOf(interactiveSid, groupSidOut)),
            )
            val sid = groupSidOut.getPointer(0)
            try {
                val member = Memory(4)
                requireWin32Success(
                    "check-interactive-token-membership",
                    a("CheckTokenMembership").invokeInt(arrayOf(token, sid, member)),
                )
                return member.getInt(0) != 0
            } finally {
                k("LocalFree").invokePointer(arrayOf(sid))
            }
        }

        private fun verifyInstalledUiProcess(process: Pointer) {
            val path = Memory(32 * 1024L)
            val chars = Memory(4).also { it.setInt(0, 16 * 1024) }
            requireWin32Success(
                "query-caller-image-name",
                k("QueryFullProcessImageNameW").invokeInt(arrayOf(process, 0, path, chars)),
            )
            val actual = path.getWideString(0).replace('/', '\\')
            val programFiles = System.getenv("ProgramFiles")
                ?: throw IllegalStateException("ProgramFiles is required for the Windows network service")
            val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
            require(actual.equals(expected, ignoreCase = true)) {
                "Named-pipe caller is not the installed Ozero desktop application"
            }
        }

        private fun read(pipe: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            val succeeded = k("ReadFile").invokeInt(arrayOf(pipe, memory, length, count, Pointer.NULL)) != 0
            val errorCode = if (succeeded) 0 else Native.getLastError()
            return WindowsPipeReadResult.byteCount(succeeded, count.getInt(0), errorCode)
        }

        private fun requireWin32Success(stage: String, result: Int) {
            if (result == 0) throw win32Failure(stage)
        }

        private fun win32Failure(stage: String): IllegalStateException =
            IllegalStateException("Windows service stage $stage failed (Win32 error ${Native.getLastError()})")

        private fun write(pipe: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(k("WriteFile").invokeInt(arrayOf(pipe, memory, length, count, Pointer.NULL)) != 0) {
                "Named-pipe write failed"
            }
            return count.getInt(0)
        }

        private class ServiceMain(private val body: () -> Unit) : StdCallLibrary.StdCallCallback {
            fun invoke(argc: Int, argv: Pointer) = body()
        }

        private class ControlHandler(private val body: (Int) -> Int) : StdCallLibrary.StdCallCallback {
            fun invoke(control: Int, eventType: Int, eventData: Pointer?, context: Pointer?): Int = body(control)
        }

        private class HandleInputStream(private val pipe: Pointer, private val api: WinApi) : java.io.InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val memory = Memory(length.toLong())
                val count = api.read(pipe, memory, length)
                if (count == 0) return -1
                memory.read(0, buffer, offset, count)
                return count
            }
        }

        private class HandleOutputStream(private val pipe: Pointer, private val api: WinApi) : java.io.OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()))
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                var written = 0
                while (written < length) {
                    val chunk = minOf(length - written, 16 * 1024)
                    val memory = Memory(chunk.toLong())
                    memory.write(0, buffer, offset + written, chunk)
                    val count = api.write(pipe, memory, chunk)
                    check(count > 0) { "Named-pipe write made no progress" }
                    written += count
                }
            }
        }
    }
}

internal class WindowsNetworkServiceStartupRecovery(
    private val retryDelay: () -> Unit = { Thread.sleep(1_000) },
) {
    fun recover(recover: () -> Unit, onFailure: (Throwable) -> Unit) {
        while (true) {
            try {
                recover()
                return
            } catch (failure: Throwable) {
                onFailure(failure)
                retryDelay()
            }
        }
    }
}
