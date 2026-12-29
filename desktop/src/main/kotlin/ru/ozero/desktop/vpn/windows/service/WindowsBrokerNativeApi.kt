package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString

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

internal sealed class WindowsBrokerNativeApi(
    private val nativeCalls: WindowsNetworkServiceNativeCalls,
    private val programFilesPath: () -> String?,
) {
    companion object {
        private const val SERVICE_NAME = "OzeroNetworkBroker"
        private const val SC_MANAGER_CONNECT = 0x0001
        private const val SERVICE_QUERY_CONFIG = 0x0001
        private const val SERVICE_QUERY_STATUS = 0x0004
        private const val SERVICE_RUNNING = 4
        private const val SC_STATUS_PROCESS_INFO = 0
        private const val MAX_SERVICE_CONFIG_BYTES = 64 * 1024
    }

    internal fun lastError(): Int = nativeCalls.lastError()

    open fun waitNamedPipe(name: WString, timeout: Int): Int =
        nativeCalls.kernelInt("WaitNamedPipeW", arrayOf(name, timeout))
    open fun createFile(
        name: WString,
        access: Int,
        share: Int,
        security: Pointer?,
        creation: Int,
        flags: Int,
        template: Pointer?,
    ): Pointer? = nativeCalls.kernelPointer(
        "CreateFileW", arrayOf(name, access, share, security, creation, flags, template),
    )

    open fun read(handle: Pointer, memory: Memory, length: Int): Int {
        val count = Memory(4)
        check(nativeCalls.kernelInt("ReadFile", arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
            "Windows network service pipe read failed"
        }
        return count.getInt(0)
    }

    open fun write(handle: Pointer, memory: Memory, length: Int): Int {
        val count = Memory(4)
        check(nativeCalls.kernelInt("WriteFile", arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
            "Windows network service pipe write failed"
        }
        return count.getInt(0)
    }

    open fun close(handle: Pointer) {
        nativeCalls.kernelInt("CloseHandle", arrayOf(handle))
    }

    internal open fun newPacketIo(handle: Pointer): WindowsPacketDuplexIo =
        WindowsOverlappedPacketIo(handle, nativeCalls)

    open fun cancelControlIo(handle: Pointer) {
        val cancelled = nativeCalls.kernelInt("CancelIoEx", arrayOf(handle, Pointer.NULL)) != 0
        val error = if (cancelled) 0 else nativeCalls.lastError()
        check(cancelled || error == 1168) { "Could not cancel Windows broker control I/O" }
    }

    open fun closePacketHandle(handle: Pointer) {
        check(nativeCalls.kernelInt("CloseHandle", arrayOf(handle)) != 0) {
            "Could not release Windows packet pipe handle"
        }
    }

    open fun verifyServiceServer(pipe: Pointer, onStage: (String) -> Unit) {
        val (readPid, pipeServerPid, pidError) = queryPipeServerPid(pipe)
        onStage("service-identity-pid succeeded=$readPid win32Error=$pidError")
        check(readPid) { "Could not authenticate network service process" }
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
                closeServiceHandle(it)
            }
            manager?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                closeServiceHandle(it)
            }
        }
    }

    internal open fun queryPipeServerPid(pipe: Pointer): Triple<Boolean, Int, Int> {
        val pidOut = Memory(4)
        val readPid = nativeCalls.kernelInt("GetNamedPipeServerProcessId", arrayOf(pipe, pidOut)) != 0
        return Triple(readPid, pidOut.getInt(0), if (readPid) 0 else nativeCalls.lastError())
    }

    internal open fun openServiceManager(onStage: (String) -> Unit): Pointer? {
        val handle = nativeCalls.advapiPointer(
            "OpenSCManagerW", arrayOf(Pointer.NULL, Pointer.NULL, SC_MANAGER_CONNECT),
        )
        val opened = handle != null && Pointer.nativeValue(handle) != 0L
        val error = if (opened) 0 else nativeCalls.lastError()
        onStage("service-identity-scm-open succeeded=$opened win32Error=$error")
        check(opened) { "Could not query installed network service (Win32 error $error)" }
        return handle
    }

    internal open fun openBrokerService(manager: Pointer?, onStage: (String) -> Unit): Pointer? {
        val handle = nativeCalls.advapiPointer(
            "OpenServiceW", arrayOf(manager, WString(SERVICE_NAME), SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS),
        )
        val opened = handle != null && Pointer.nativeValue(handle) != 0L
        val error = if (opened) 0 else nativeCalls.lastError()
        onStage("service-identity-scm-service-open succeeded=$opened win32Error=$error")
        check(opened) { "Could not query installed network service (Win32 error $error)" }
        return handle
    }

    internal open fun queryBrokerStatus(service: Pointer?, onStage: (String) -> Unit): WindowsBrokerServiceStatus {
        val status = WindowsBrokerServiceStatus()
        val bytesNeeded = Memory(Integer.BYTES.toLong())
        val queried = nativeCalls.advapiInt(
            "QueryServiceStatusEx",
            arrayOf(service, SC_STATUS_PROCESS_INFO, status.pointer, status.size(), bytesNeeded),
        ) != 0
        val error = if (queried) 0 else nativeCalls.lastError()
        onStage("service-identity-scm-status succeeded=$queried win32Error=$error")
        check(queried) { "Could not query installed network service status (Win32 error $error)" }
        status.read()
        return status
    }

    internal open fun queryBrokerCommand(service: Pointer?, onStage: (String) -> Unit): String {
        val requiredBytes = Memory(Integer.BYTES.toLong())
        nativeCalls.advapiInt("QueryServiceConfigW", arrayOf(service, Pointer.NULL, 0, requiredBytes))
        val configSize = requiredBytes.getInt(0)
        val sizeError = nativeCalls.lastError()
        onStage("service-identity-scm-config-size bytes=$configSize win32Error=$sizeError")
        check(configSize in 1..MAX_SERVICE_CONFIG_BYTES) {
            "Installed network service configuration size is invalid (Win32 error $sizeError)"
        }
        val configBuffer = Memory(configSize.toLong())
        val queried = nativeCalls.advapiInt(
            "QueryServiceConfigW", arrayOf(service, configBuffer, configSize, requiredBytes),
        ) != 0
        val error = if (queried) 0 else nativeCalls.lastError()
        onStage("service-identity-scm-config succeeded=$queried win32Error=$error")
        check(queried) { "Could not query installed network service configuration (Win32 error $error)" }
        return WindowsBrokerServiceConfig(configBuffer).also { it.read() }.binaryPath?.getWideString(0).orEmpty()
    }

    internal open fun expectedBrokerCommand(onStage: (String) -> Unit): String {
        val programFiles = programFilesPath()
        onStage("service-identity-program-files-present=${programFiles != null}")
        checkNotNull(programFiles) { "ProgramFiles is required for the Windows network service" }
        val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
        return "\"$expected\" --windows-network-service"
    }

    internal open fun closeServiceHandle(handle: Pointer) {
        nativeCalls.advapiInt("CloseServiceHandle", arrayOf(handle))
    }

    private fun requireTrustedServiceIdentity(
        pipeServerPid: Int,
        status: WindowsBrokerServiceStatus,
        command: String,
        expectedCommand: String,
        onStage: (String) -> Unit,
    ) {
        val matches = WindowsNetworkBrokerClient.isTrustedServiceIdentity(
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
