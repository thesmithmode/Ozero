package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.LastErrorException
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.WinCrypt
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal enum class WindowsWarpRuntimeFileRole {
    EXECUTABLE,
    SUPPORT_DLL,
    ENCRYPTED_CONFIG,
    DIRECTORY,
    OTHER,
}

internal data class WindowsWarpRuntimeDeleteTarget(
    val role: WindowsWarpRuntimeFileRole,
    val isDirectory: Boolean,
    val isReadOnly: Boolean,
)

internal data class WindowsWarpRuntimeDeleteResult(val deleted: Boolean, val errorCode: Int = 0)

/** Keeps install rollback ordering independently testable without invoking SCM, DPAPI, or ProcessBuilder. */
internal object WindowsAmneziaWarpInstallFailureCleanup {
    fun rethrow(
        failure: Throwable,
        installAttempted: Boolean,
        recover: () -> Unit,
        deleteRuntime: () -> Unit,
    ): Nothing {
        if (installAttempted) {
            runCatching(recover).onFailure {
                failure.addSuppressed(it)
                throw IOException("AmneziaWG installation failed and service cleanup remains pending.", failure)
            }
        }
        runCatching(deleteRuntime).onFailure(failure::addSuppressed)
        if (failure is IOException || failure is IllegalArgumentException) throw failure
        throw IOException("The official AmneziaWG Windows tunnel service could not be started.", failure)
    }
}

internal class WindowsWarpRuntimeDeletionFailure(
    val role: WindowsWarpRuntimeFileRole,
    val isReadOnly: Boolean,
    val errorCode: Int,
) : IOException(
    "Service WARP runtime cleanup failed role=${role.name} readonly=$isReadOnly win32Error=$errorCode",
)

private const val INVALID_FILE_ATTRIBUTES = -1
private const val FILE_ATTRIBUTE_READONLY = 0x1
private const val FILE_ATTRIBUTE_DIRECTORY = 0x10
private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
private const val PROCESS_SYNCHRONIZE = 0x0010_0000
private const val WAIT_OBJECT_0 = 0
private const val WAIT_TIMEOUT = 258
private const val SERVICE_STOPPED = 1

internal object WindowsAmneziaWarpServiceIdentity {
    fun names(tunnelName: String): List<String> =
        listOf("AmneziaWGTunnel\$$tunnelName", "WireGuardTunnel\$$tunnelName")

    fun supports(name: String): Boolean {
        val separator = name.indexOf('\$')
        return separator > 0 &&
            name.indexOf('\$', separator + 1) == -1 &&
            name.substring(0, separator) in setOf("AmneziaWGTunnel", "WireGuardTunnel") &&
            name.substring(separator + 1).matches(Regex("ozero[A-Za-z0-9]{9}"))
    }
}

private fun serviceRuntimeRootPath(environment: (String) -> String? = System::getenv): Path {
    val programData = Path.of(environment("ProgramData") ?: throw IOException("ProgramData is unavailable."))
        .toAbsolutePath().normalize()
    val appRoot = programData.resolve("Ozero")
    val root = appRoot.resolve("WarpRuntime").normalize()
    require(root.startsWith(programData) && root.parent == appRoot) {
        "The Windows WARP service runtime escaped ProgramData."
    }
    return root
}

/** Retries only transient Win32 deletion failures while every caller revalidates the protected service state. */
internal object WindowsWarpRuntimeFileDeletion {
    const val ERROR_FILE_NOT_FOUND = 2
    const val ERROR_PATH_NOT_FOUND = 3
    const val ERROR_ACCESS_DENIED = 5
    const val ERROR_SHARING_VIOLATION = 32
    const val ERROR_LOCK_VIOLATION = 33
    private const val MAX_ATTEMPTS = 6
    private val retryBudgetNanos = TimeUnit.MILLISECONDS.toNanos(1_500)
    private val retryDelayNanos = TimeUnit.MILLISECONDS.toNanos(100)
    private val missingCodes = setOf(ERROR_FILE_NOT_FOUND, ERROR_PATH_NOT_FOUND)
    private val transientFileDeleteCodes = setOf(ERROR_SHARING_VIOLATION, ERROR_LOCK_VIOLATION)

    fun delete(
        assertTunnelUnregistered: () -> Unit,
        inspect: () -> WindowsWarpRuntimeDeleteTarget?,
        delete: (WindowsWarpRuntimeDeleteTarget) -> WindowsWarpRuntimeDeleteResult,
        retryStartedAtNanos: Long? = null,
        nowNanos: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = ::sleep,
    ) {
        val startedAt = retryStartedAtNanos ?: nowNanos()
        repeat(MAX_ATTEMPTS) { attemptNumber ->
            assertTunnelUnregistered()
            val target = inspect() ?: return
            val result = delete(target)
            if (result.deleted || result.errorCode in missingCodes) return
            val transient = result.errorCode in transientFileDeleteCodes
            if (!transient || target.isDirectory || target.isReadOnly) {
                throw deletionFailure(target, result.errorCode)
            }
            val remainingNanos = retryBudgetNanos - (nowNanos() - startedAt)
            if (remainingNanos <= 0 || attemptNumber == MAX_ATTEMPTS - 1) {
                throw deletionFailure(target, result.errorCode)
            }
            sleepNanos(minOf(retryDelayNanos, remainingNanos))
        }
    }

    fun role(fileName: String?, isDirectory: Boolean): WindowsWarpRuntimeFileRole = when {
        isDirectory -> WindowsWarpRuntimeFileRole.DIRECTORY
        fileName == "amneziawg.exe" -> WindowsWarpRuntimeFileRole.EXECUTABLE
        fileName == "wintun.dll" -> WindowsWarpRuntimeFileRole.SUPPORT_DLL
        fileName?.endsWith(".conf.dpapi", ignoreCase = true) == true ->
            WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG
        else -> WindowsWarpRuntimeFileRole.OTHER
    }

    private fun deletionFailure(target: WindowsWarpRuntimeDeleteTarget, errorCode: Int) =
        WindowsWarpRuntimeDeletionFailure(target.role, target.isReadOnly, errorCode)

    private fun sleep(nanos: Long) {
        val millis = TimeUnit.NANOSECONDS.toMillis(nanos)
        val remainder = (nanos - TimeUnit.MILLISECONDS.toNanos(millis)).toInt()
        try {
            Thread.sleep(millis, remainder)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("WARP runtime cleanup retry was interrupted.", failure)
        }
    }
}

internal open class WindowsAmneziaWarpServiceStatus : Structure() {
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

internal object WindowsAmneziaWarpServiceProcessIdentity {
    fun processId(status: WindowsAmneziaWarpServiceStatus): Int? {
        if (status.currentState == SERVICE_STOPPED && status.processId == 0) return null
        if (status.currentState != SERVICE_STOPPED && status.processId > 0) return status.processId
        throw IOException("AmneziaWG service process identity is ambiguous.")
    }

    fun requireSameRunningProcess(expectedProcessId: Int, status: WindowsAmneziaWarpServiceStatus): Boolean {
        val currentProcessId = processId(status) ?: return false
        check(currentProcessId == expectedProcessId) { "AmneziaWG service process identity changed during cleanup." }
        return true
    }
}

internal fun interface WindowsAmneziaWarpProcessExitHandle {
    fun awaitExit(timeoutMillis: Int): Boolean
}

internal interface WindowsAmneziaWarpCapturedProcessHandle : WindowsAmneziaWarpProcessExitHandle, AutoCloseable

internal object WindowsAmneziaWarpProcessWait {
    fun awaitAll(
        handles: List<WindowsAmneziaWarpProcessExitHandle>,
        timeoutMillis: Int,
        nowNanos: () -> Long = System::nanoTime,
    ): Boolean {
        require(timeoutMillis >= 0)
        val startedAtNanos = nowNanos()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
        return handles.all { handle ->
            val remainingNanos = timeoutNanos - (nowNanos() - startedAtNanos)
            if (remainingNanos < 0) return false
            handle.awaitExit(TimeUnit.NANOSECONDS.toMillis(remainingNanos).toInt())
        }
    }
}

internal class WindowsAmneziaWarpProcessHandle(
    private val handle: Pointer,
    private val kernel: WindowsLibraryCalls = JnaWindowsLibrary(WindowsSystemLibraries.kernel32),
) : WindowsAmneziaWarpCapturedProcessHandle {
    private var closed = false

    override fun awaitExit(timeoutMillis: Int): Boolean {
        val result = kernel.int("WaitForSingleObject", handle, timeoutMillis)
        return when (result) {
            WAIT_OBJECT_0 -> true
            WAIT_TIMEOUT -> false
            else -> throw IOException("AmneziaWG service process exit could not be confirmed.")
        }
    }

    override fun close() {
        if (closed) return
        kernel.int("CloseHandle", handle)
        closed = true
    }
}

internal class WindowsWarpRuntimeTreeCleaner(
    private val runtimeRoot: Path,
    private val tunnelDirectory: Path,
    private val assertTunnelUnregistered: () -> Unit,
    private val requireSecureDirectory: (Path) -> Unit,
    private val inspectOverride: ((Path) -> WindowsWarpRuntimeDeleteTarget?)? = null,
    private val deleteOverride: ((Path, WindowsWarpRuntimeDeleteTarget) -> WindowsWarpRuntimeDeleteResult)? = null,
    private val attributesFor: (Path) -> Int = ::windowsWarpFileAttributes,
    private val deleteNative: (String, Path) -> Int = ::deleteWindowsWarpEntry,
) {
    fun delete() {
        assertTunnelUnregistered()
        val retryStartedAtNanos = System.nanoTime()
        Files.walk(tunnelDirectory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { path ->
                val normalized = path.toAbsolutePath().normalize()
                require(normalized == tunnelDirectory || normalized.startsWith(tunnelDirectory)) {
                    "The Windows WARP cleanup path escaped its service directory."
                }
                WindowsWarpRuntimeFileDeletion.delete(
                    assertTunnelUnregistered = assertTunnelUnregistered,
                    inspect = {
                        if (inspectOverride != null) inspectOverride.invoke(normalized) else inspect(normalized)
                    },
                    delete = { target ->
                        if (deleteOverride != null) {
                            deleteOverride.invoke(normalized, target)
                        } else {
                            deleteEntry(normalized, target)
                        }
                    },
                    retryStartedAtNanos = retryStartedAtNanos,
                )
            }
        }
    }

    private fun inspect(path: Path): WindowsWarpRuntimeDeleteTarget? {
        requireSecureDirectory(runtimeRoot)
        if (!Files.exists(tunnelDirectory, LinkOption.NOFOLLOW_LINKS)) return null
        requireSecureDirectory(tunnelDirectory)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        var ancestor = path.parent
        while (ancestor != null && ancestor.startsWith(tunnelDirectory)) {
            requireSecureDirectory(ancestor)
            if (ancestor == tunnelDirectory) break
            ancestor = ancestor.parent
        }
        val fileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(!fileAttributes.isSymbolicLink && !fileAttributes.isOther) {
            "The Windows WARP runtime contains an unsafe filesystem entry."
        }
        val attributes = attributesFor(path)
        require(attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_REPARSE_POINT == 0) {
            "The Windows WARP runtime contains an unavailable or reparse entry."
        }
        val isDirectory = attributes and FILE_ATTRIBUTE_DIRECTORY != 0
        require(isDirectory == fileAttributes.isDirectory && (isDirectory || fileAttributes.isRegularFile)) {
            "The Windows WARP runtime entry has an unexpected filesystem type."
        }
        return WindowsWarpRuntimeDeleteTarget(
            role = WindowsWarpRuntimeFileDeletion.role(path.fileName?.toString(), isDirectory),
            isDirectory = isDirectory,
            isReadOnly = !isDirectory && attributes and FILE_ATTRIBUTE_READONLY != 0,
        )
    }

    private fun deleteEntry(path: Path, target: WindowsWarpRuntimeDeleteTarget): WindowsWarpRuntimeDeleteResult {
        val functionName = if (target.isDirectory) "RemoveDirectoryW" else "DeleteFileW"
        return try {
            val deleted = deleteNative(functionName, path) != 0
            WindowsWarpRuntimeDeleteResult(deleted, if (deleted) 0 else Native.getLastError())
        } catch (failure: LastErrorException) {
            WindowsWarpRuntimeDeleteResult(false, failure.errorCode)
        }
    }
}

private fun windowsWarpFileAttributes(path: Path): Int = WindowsSystemLibraries.kernel32
    .getFunction("GetFileAttributesW", Function.ALT_CONVENTION)
    .invokeInt(arrayOf(WString(path.toString())))

private fun deleteWindowsWarpEntry(functionName: String, path: Path): Int {
    val function = WindowsSystemLibraries.kernel32.getFunction(
        functionName,
        Function.ALT_CONVENTION or Function.THROW_LAST_ERROR,
    )
    Native.setLastError(0)
    return function.invokeInt(arrayOf(WString(path.toString())))
}

internal object WindowsAmneziaWarpServiceProcessInspector {
    /** Small seam around SCM and process calls so ownership and cleanup branches can be tested off Windows. */
    internal interface NativeCalls {
        fun openManager(): Pointer?
        fun openService(manager: Pointer?, name: String): Pointer?
        fun queryBinaryPath(service: Pointer?): String
        fun queryStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus
        fun openProcess(processId: Int): Pointer?
        fun lastError(): Int
        fun closeServiceHandle(handle: Pointer)
        fun closeProcessHandle(handle: Pointer)
        fun createProcessHandle(handle: Pointer): WindowsAmneziaWarpCapturedProcessHandle
    }

    private val nativeCalls: NativeCalls = JnaNativeCalls

    internal fun queryWindowsServiceBinaryPath(name: String): String? {
        return queryWindowsServiceBinaryPath(name, nativeCalls)
    }

    internal fun queryWindowsServiceBinaryPath(name: String, calls: NativeCalls): String? {
        require(
            WindowsAmneziaWarpServiceIdentity.supports(name),
        ) {
            "Invalid AmneziaWG service identity."
        }
        var manager: Pointer? = null
        var service: Pointer? = null
        try {
            manager = calls.openManager()
            if (!validHandle(manager)) throw IOException("Windows Service Control Manager could not be opened.")
            service = calls.openService(manager, name)
            if (!validHandle(service)) {
                if (calls.lastError() == ERROR_SERVICE_DOES_NOT_EXIST) return null
                throw IOException("Windows tunnel service identity could not be queried.")
            }
            return calls.queryBinaryPath(service)
        } finally {
            closeServiceHandles(calls, service, manager)
        }
    }

    internal fun ownsPipe(tunnel: String, pid: Int): Boolean {
        require(tunnel.matches(Regex("ozero[a-zA-Z0-9]{9}")))
        return ownsRuntimePipe(tunnel, pid, serviceRuntimeRootPath(), nativeCalls)
    }

    internal fun ownsRuntimePipe(tunnel: String, pid: Int, root: Path, calls: NativeCalls): Boolean {
        val executable = root.resolve(tunnel).resolve("amneziawg.exe")
        return WindowsAmneziaWarpServiceIdentity.names(tunnel).any { name ->
            captureOwnedServiceProcess(name, executable, calls, pid)?.use { !it.awaitExit(0) } == true
        }
    }

    internal fun captureOwnedServiceProcess(
        name: String,
        expectedExecutable: Path,
    ): WindowsAmneziaWarpCapturedProcessHandle? {
        return captureOwnedServiceProcess(name, expectedExecutable, nativeCalls)
    }

    internal fun captureOwnedServiceProcess(
        name: String,
        expectedExecutable: Path,
        calls: NativeCalls,
        pipePid: Int? = null,
    ): WindowsAmneziaWarpCapturedProcessHandle? {
        require(WindowsAmneziaWarpServiceIdentity.supports(name)) {
            "Invalid AmneziaWG service identity."
        }
        var manager: Pointer? = null
        var service: Pointer? = null
        var process: Pointer? = null
        try {
            manager = calls.openManager()
            if (!validHandle(manager)) throw IOException("Windows Service Control Manager could not be opened.")
            service = calls.openService(manager, name)
            if (!validHandle(service)) {
                if (calls.lastError() == ERROR_SERVICE_DOES_NOT_EXIST) return null
                throw IOException("AmneziaWG service identity could not be revalidated.")
            }
            val configuredBinary = calls.queryBinaryPath(service)
            check(WindowsAmneziaWarpSessionProvider().isOwnedServiceBinary(configuredBinary, expectedExecutable)) {
                "AmneziaWG service binary changed during cleanup."
            }
            val initialStatus = calls.queryStatus(service)
            val processId = WindowsAmneziaWarpServiceProcessIdentity.processId(initialStatus) ?: return null
            if (pipePid != null && processId != pipePid) return null
            process = calls.openProcess(processId)
            if (!validHandle(process)) {
                val error = calls.lastError()
                val currentStatus = calls.queryStatus(service)
                check(WindowsAmneziaWarpServiceProcessIdentity.processId(currentStatus) == null) {
                    "AmneziaWG service process handle could not be acquired (Win32 error $error)."
                }
                return null
            }
            val currentBinary = calls.queryBinaryPath(service)
            check(WindowsAmneziaWarpSessionProvider().isOwnedServiceBinary(currentBinary, expectedExecutable)) {
                "AmneziaWG service binary changed during cleanup."
            }
            val currentStatus = calls.queryStatus(service)
            val processHandle = requireNotNull(process)
            if (!WindowsAmneziaWarpServiceProcessIdentity.requireSameRunningProcess(processId, currentStatus)) {
                calls.closeProcessHandle(processHandle)
                process = null
                return null
            }
            return calls.createProcessHandle(processHandle).also { process = null }
        } finally {
            process?.takeIf(::validHandle)?.let {
                calls.closeProcessHandle(it)
            }
            closeServiceHandles(calls, service, manager)
        }
    }

    private fun closeServiceHandles(calls: NativeCalls, service: Pointer?, manager: Pointer?) {
        service?.takeIf(::validHandle)?.let(calls::closeServiceHandle)
        manager?.takeIf(::validHandle)?.let(calls::closeServiceHandle)
    }

    private object JnaNativeCalls : NativeCalls {
        override fun openManager(): Pointer? = WindowsSystemLibraries.advapi32
            .getFunction("OpenSCManagerW", Function.ALT_CONVENTION)
            .invokePointer(arrayOf(Pointer.NULL, Pointer.NULL, SC_MANAGER_CONNECT))

        override fun openService(manager: Pointer?, name: String): Pointer? = WindowsSystemLibraries.advapi32
            .getFunction("OpenServiceW", Function.ALT_CONVENTION)
            .invokePointer(arrayOf(manager, WString(name), SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS))

        override fun queryBinaryPath(service: Pointer?): String = queryServiceBinaryPath(service)

        override fun queryStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus =
            queryAmneziaWarpServiceStatus(service)

        override fun openProcess(processId: Int): Pointer? = WindowsSystemLibraries.kernel32
            .getFunction("OpenProcess", Function.ALT_CONVENTION)
            .invokePointer(arrayOf(PROCESS_SYNCHRONIZE, 0, processId))

        override fun lastError(): Int = Native.getLastError()

        override fun closeServiceHandle(handle: Pointer) {
            WindowsSystemLibraries.advapi32.getFunction("CloseServiceHandle", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(handle))
        }

        override fun closeProcessHandle(handle: Pointer) {
            WindowsSystemLibraries.kernel32.getFunction("CloseHandle", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(handle))
        }

        override fun createProcessHandle(handle: Pointer): WindowsAmneziaWarpCapturedProcessHandle =
            WindowsAmneziaWarpProcessHandle(handle)
    }

    private fun queryServiceBinaryPath(service: Pointer?): String =
        readServiceBinaryPath(service, JnaWindowsLibrary(WindowsSystemLibraries.advapi32))

    internal fun readServiceBinaryPath(service: Pointer?, api: WindowsLibraryCalls): String {
        val requiredBytes = Memory(Integer.BYTES.toLong())
        api.int("QueryServiceConfigW", service, Pointer.NULL, 0, requiredBytes)
        val size = requiredBytes.getInt(0)
        if (size !in 1..MAX_SERVICE_CONFIG_BYTES) {
            throw IOException("Windows tunnel service configuration size is invalid.")
        }
        val buffer = Memory(size.toLong())
        check(
            api.int("QueryServiceConfigW", service, buffer, size, requiredBytes) != 0,
        ) { "Windows tunnel service configuration could not be read." }
        return WindowsAmneziaWarpServiceConfig(buffer).also { it.read() }.binaryPath?.getWideString(0)
            ?: throw IOException("Windows tunnel service binary path is missing.")
    }

    private fun queryAmneziaWarpServiceStatus(service: Pointer?): WindowsAmneziaWarpServiceStatus =
        readServiceStatus(service, JnaWindowsLibrary(WindowsSystemLibraries.advapi32))

    internal fun readServiceStatus(service: Pointer?, api: WindowsLibraryCalls): WindowsAmneziaWarpServiceStatus {
        val status = WindowsAmneziaWarpServiceStatus()
        val bytesNeeded = Memory(Integer.BYTES.toLong())
        check(
            api.int(
                "QueryServiceStatusEx", service, SC_STATUS_PROCESS_INFO, status.pointer, status.size(), bytesNeeded,
            ) != 0,
        ) { "AmneziaWG service status could not be queried." }
        status.read()
        return status
    }

    internal fun validHandle(handle: Pointer?): Boolean = handle != null && Pointer.nativeValue(handle) != 0L

    private const val SC_MANAGER_CONNECT = 0x0001
    private const val SERVICE_QUERY_CONFIG = 0x0001
    private const val SERVICE_QUERY_STATUS = 0x0004
    private const val SC_STATUS_PROCESS_INFO = 0
    private const val ERROR_SERVICE_DOES_NOT_EXIST = 1060
    private const val MAX_SERVICE_CONFIG_BYTES = 64 * 1024
}

internal open class WindowsAmneziaWarpServiceConfig(memory: Memory) : Structure(memory) {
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
}

internal class WindowsWarpRecoveryOperations(
    val query: (String) -> String?,
    val prepareDirectory: (Path) -> Unit,
    val capture: (String, Path) -> WindowsAmneziaWarpCapturedProcessHandle?,
    val uninstall: (Path, String) -> Unit,
    val deleteRuntime: (Path) -> Unit,
)

internal class WindowsWarpServiceHost(
    val isWindows: () -> Boolean,
    val recover: (String) -> Unit,
    val environment: (String) -> String?,
    val attributes: (Path) -> Int,
    val delete: (String, Path) -> Int,
    val launch: (ProcessBuilder) -> Process,
    val openResource: (String) -> InputStream?,
    val crypt: () -> WindowsLibraryCalls,
    val kernel: () -> WindowsLibraryCalls,
    val query: (String) -> String?,
)

/** Uses the pinned official AmneziaWG Windows service and Wintun driver. */
class WindowsAmneziaWarpSessionProvider internal constructor(private val host: WindowsWarpServiceHost) {
    constructor() : this(
        WindowsWarpServiceHost(
            isWindows = { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) },
            recover = { WindowsAmneziaWarpSessionProvider().recoverServiceTunnel(it) },
            environment = System::getenv,
            attributes = ::windowsWarpFileAttributes,
            delete = ::deleteWindowsWarpEntry,
            launch = { it.start() },
            openResource = WindowsAmneziaWarpSessionProvider::class.java::getResourceAsStream,
            crypt = { JnaWindowsLibrary(WindowsSystemLibraries.crypt32) },
            kernel = { JnaWindowsLibrary(WindowsSystemLibraries.kernel32) },
            query = WindowsAmneziaWarpServiceProcessInspector::queryWindowsServiceBinaryPath,
        ),
    )

    /** Installs a tunnel from the service-owned runtime. This API is called only inside the LocalSystem broker. */
    internal fun installServiceTunnel(configIni: String, tunnelName: String): WindowsAmneziaWarpSession {
        check(host.isWindows()) {
            "The official AmneziaWG service provider can run only on Windows."
        }
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The service-owned WARP tunnel name is invalid."
        }
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        val root = serviceRuntimeRoot(create = true)
        require(
            WindowsAmneziaWarpServiceIdentity.names(tunnelName).none {
                host.query(it) != null
            },
        ) {
            "The generated AmneziaWG tunnel identity is already registered."
        }
        val directory = root.resolve(tunnelName)
        Files.createDirectory(directory)
        var installAttempted = false
        try {
            restrictDirectoryAcl(directory)
            requireSecureDirectory(root)
            requireSecureDirectory(directory)
            val binary = readResource(EXE_RESOURCE, MAX_EXE_BYTES)
            val wintun = readResource(WINTUN_RESOURCE, MAX_WINTUN_BYTES)
            val identities = readSourceManifest()
            verifySha256(binary, identities.exeSha256, "AmneziaWG Windows executable")
            verifySha256(wintun, identities.wintunSha256, "Wintun runtime")
            Files.write(directory.resolve(EXE_FILE), binary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.write(directory.resolve(WINTUN_FILE), wintun, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            val externalRoutingConfig = withRoutingTableDisabled(configIni)
            val encryptedConfig = protectForMachine(
                externalRoutingConfig.toByteArray(StandardCharsets.UTF_8),
                tunnelName,
            )
            val configPath = directory.resolve("$tunnelName.conf.dpapi")
            try {
                Files.write(configPath, encryptedConfig, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } finally {
                encryptedConfig.fill(0)
            }
            installAttempted = true
            requireSecureDirectory(root)
            requireSecureDirectory(directory)
            runCommand(
                directory.resolve(EXE_FILE),
                directory,
                "/installtunnelservice",
                configPath.toAbsolutePath().toString(),
            )
            return WindowsAmneziaWarpSession(tunnelName, host.recover)
        } catch (failure: Throwable) {
            WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                failure = failure,
                installAttempted = installAttempted,
                recover = { host.recover(tunnelName) },
                deleteRuntime = { deleteTree(directory, root) },
            )
        }
    }

    /** Recovery is idempotent across a crash after SCM removal but before the journal was cleared. */
    internal fun recoverServiceTunnel(tunnelName: String) {
        check(host.isWindows()) {
            "The official AmneziaWG service provider can run only on Windows."
        }
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The service-owned WARP tunnel name is invalid."
        }
        val root = serviceRuntimeRoot(create = false)
        val operations = WindowsWarpRecoveryOperations(
            query = WindowsAmneziaWarpServiceProcessInspector::queryWindowsServiceBinaryPath,
            prepareDirectory = { directory ->
                restrictDirectoryAcl(directory)
                requireSecureDirectory(root)
                requireSecureDirectory(directory)
            },
            capture = WindowsAmneziaWarpServiceProcessInspector::captureOwnedServiceProcess,
            uninstall = { executable, name ->
                runCommand(executable, executable.parent, "/uninstalltunnelservice", name)
            },
            deleteRuntime = { directory -> deleteTree(directory, root) },
        )
        recoverRuntime(tunnelName, root, operations)
    }

    internal fun recoverRuntime(tunnelName: String, root: Path, operations: WindowsWarpRecoveryOperations) {
        val directory = root.resolve(tunnelName)
        require(directory.normalize().parent == root.normalize()) {
            "The Windows WARP runtime escaped its fixed service directory."
        }
        val executable = directory.resolve(EXE_FILE)
        val serviceNames = WindowsAmneziaWarpServiceIdentity.names(tunnelName).mapNotNull { name ->
            operations.query(name)?.let { name to it }
        }
        val processHandles = mutableListOf<WindowsAmneziaWarpCapturedProcessHandle>()
        var processExit = "not-observed"
        try {
            if (serviceNames.isNotEmpty()) {
                require(serviceNames.all { (_, binaryPath) -> isOwnedServiceBinary(binaryPath, executable) }) {
                    "The AmneziaWG tunnel identity belongs to another installed service."
                }
                require(Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    "The registered AmneziaWG tunnel has no service-owned runtime directory."
                }
                require(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    "The Windows WARP runtime directory is unsafe."
                }
                operations.prepareDirectory(directory)
                require(
                    !Files.isSymbolicLink(executable) &&
                        Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS),
                ) {
                    "The Windows WARP runtime executable is unsafe."
                }
                serviceNames.forEach { (name, _) ->
                    operations.capture(name, executable)
                        ?.let(processHandles::add)
                }
                operations.uninstall(executable, tunnelName)
                if (processHandles.isNotEmpty()) {
                    processExit = "timeout"
                    check(
                        WindowsAmneziaWarpProcessWait.awaitAll(
                            processHandles,
                            SERVICE_PROCESS_EXIT_TIMEOUT_MILLIS,
                        ),
                    ) {
                        "AmneziaWG service process did not exit within the cleanup limit."
                    }
                    processExit = "confirmed"
                }
                check(
                    WindowsAmneziaWarpServiceIdentity.names(tunnelName).all {
                        operations.query(it) == null
                    },
                ) {
                    "AmneziaWG tunnel service remained installed after cleanup."
                }
            }
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    "The Windows WARP runtime directory is unsafe."
                }
                operations.deleteRuntime(directory)
            }
        } catch (failure: Exception) {
            val deletionFailure = generateSequence<Throwable>(failure) { it.cause }
                .take(8)
                .filterIsInstance<WindowsWarpRuntimeDeletionFailure>()
                .firstOrNull()
            val deletionDiagnostic = deletionFailure?.let {
                " cleanupRole=${it.role.name} cleanupReadonly=${it.isReadOnly} cleanupWin32Error=${it.errorCode}"
            }.orEmpty()
            throw IOException(
                "AmneziaWG cleanup failed registeredServices=${serviceNames.size} processExit=$processExit" +
                    deletionDiagnostic,
                failure,
            )
        } finally {
            processHandles.forEach { runCatching(it::close) }
        }
    }

    internal fun withRoutingTableDisabled(configIni: String): String {
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        val lines = configIni.lines()
        val peerIndex = lines.indexOfFirst { it.trim().equals("[Peer]", ignoreCase = true) }
        require(lines.count { it.trim().equals("[Interface]", ignoreCase = true) } == 1 && peerIndex > 0) {
            "The WARP runtime profile has an invalid section layout."
        }
        require(lines.none { it.substringBefore('=').trim().equals("Table", ignoreCase = true) }) {
            "The WARP runtime profile must not override Windows route ownership."
        }
        val output = lines.toMutableList()
        var insertionIndex = peerIndex
        while (insertionIndex > 0 && output[insertionIndex - 1].isBlank()) insertionIndex--
        output.add(insertionIndex, "Table = off")
        return output.joinToString("\n").also {
            require(it.length <= MAX_CONFIG_CHARS) { "The WARP runtime profile exceeds its size limit." }
        }
    }

    private fun restrictDirectoryAcl(directory: Path) {
        requireSecureDirectory(directory)
        val systemRoot = host.environment("SystemRoot") ?: throw IOException("SystemRoot is unavailable.")
        val system32 = Path.of(systemRoot, "System32")
        val icacls = system32.resolve("icacls.exe")
        if (!Files.isRegularFile(icacls)) {
            throw IOException("Windows ACL tools are unavailable.")
        }
        val directoryArgument = directory.toAbsolutePath().toString()
        runtimeAclCommandArguments().forEach { arguments ->
            runCaptured(icacls, listOf(directoryArgument) + arguments)
        }
        requireSecureDirectory(directory)
    }

    internal fun runtimeAclCommandArguments(): List<List<String>> = listOf(
        listOf("/reset"),
        listOf(
            "/inheritance:r",
            "/grant:r",
            "*S-1-5-18:(OI)(CI)F",
            "*S-1-5-32-544:(OI)(CI)F",
        ),
        listOf("/verify"),
    )

    private fun serviceRuntimeRoot(create: Boolean): Path {
        val root = serviceRuntimeRootPath(host.environment)
        val appRoot = root.parent
        val programData = appRoot.parent
        requireSecureDirectory(programData)
        secureServiceDirectory(appRoot, create)
        secureServiceDirectory(root, create)
        return root.also {
            require(it.startsWith(programData) && it.parent == programData.resolve("Ozero")) {
                "The Windows WARP service runtime escaped ProgramData."
            }
        }
    }

    private fun secureServiceDirectory(path: Path, create: Boolean) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!create) return
            Files.createDirectory(path)
        }
        requireSecureDirectory(path)
        restrictDirectoryAcl(path)
        requireSecureDirectory(path)
    }

    private fun requireSecureDirectory(path: Path) {
        require(!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            "The Windows WARP service path is not a plain directory."
        }
        val attributes = host.attributes(path.toAbsolutePath().normalize())
        require(attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_REPARSE_POINT == 0) {
            "The Windows WARP service path is a reparse point or is unavailable."
        }
    }

    internal fun isOwnedServiceBinary(binaryPath: String, expectedExecutable: Path): Boolean {
        val command = binaryPath.trim()
        val executable = if (command.startsWith('"')) {
            val closingQuote = command.indexOf('"', 1)
            if (closingQuote < 0 || command.getOrNull(closingQuote + 1)?.isWhitespace() == false) return false
            command.substring(1, closingQuote)
        } else {
            command.takeWhile { !it.isWhitespace() }.also { if ('"' in it) return false }
        }
        return runCatching {
            Path.of(executable).toAbsolutePath().normalize() == expectedExecutable.toAbsolutePath().normalize()
        }
            .getOrDefault(false)
    }

    private fun protectForMachine(plaintext: ByteArray, name: String): ByteArray = protectProfile(
        plaintext,
        name,
        crypt = host.crypt,
        kernel = host.kernel,
    )

    internal fun protectProfile(
        plaintext: ByteArray,
        name: String,
        crypt: () -> WindowsLibraryCalls,
        kernel: () -> WindowsLibraryCalls,
    ): ByteArray {
        require(plaintext.isNotEmpty())
        val inputMemory = Memory(plaintext.size.toLong()).apply { write(0, plaintext, 0, plaintext.size) }
        val input = WinCrypt.DATA_BLOB().apply {
            cbData = plaintext.size
            pbData = inputMemory
            write()
        }
        val output = WinCrypt.DATA_BLOB().apply { write() }
        var kernel32: WindowsLibraryCalls? = null
        try {
            val cryptLibrary = crypt()
            kernel32 = kernel()
            val result = cryptLibrary.int(
                "CryptProtectData",
                input,
                WString(name),
                Pointer.NULL,
                Pointer.NULL,
                Pointer.NULL,
                CRYPTPROTECT_LOCAL_MACHINE or CRYPTPROTECT_UI_FORBIDDEN,
                output,
            )
            output.read()
            if (result == 0 || output.pbData == null || output.cbData !in 1..MAX_CONFIG_BYTES) {
                throw IOException("Windows machine DPAPI could not protect the WARP profile.")
            }
            return output.pbData!!.getByteArray(0, output.cbData)
        } finally {
            if (output.pbData != null) {
                runCatching {
                    kernel32?.pointer("LocalFree", output.pbData)
                }
            }
            inputMemory.clear(plaintext.size.toLong())
            plaintext.fill(0)
        }
    }

    private fun readSourceManifest(): WindowsAmneziaWarpManifest.RuntimeIdentity =
        WindowsAmneziaWarpManifest.parse(readResource(MANIFEST_RESOURCE, MAX_MANIFEST_BYTES))

    private fun readResource(name: String, maximumBytes: Int): ByteArray {
        val stream = host.openResource(name)
            ?: throw IOException("A required AmneziaWG Windows runtime resource is missing.")
        stream.use { input ->
            val bytes = input.readNBytes(maximumBytes + 1)
            if (bytes.isEmpty() || bytes.size > maximumBytes) {
                throw IOException("A packaged AmneziaWG Windows runtime resource has an invalid size.")
            }
            return bytes
        }
    }

    private fun verifySha256(bytes: ByteArray, expected: String, name: String) {
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
        if (actual != expected) throw IOException("$name SHA-256 did not match its pinned build manifest.")
    }

    private fun runCommand(executable: Path, directory: Path, vararg arguments: String) {
        val builder = ProcessBuilder(executable.toAbsolutePath().toString(), *arguments)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val process = host.launch(builder)
        if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("AmneziaWG Windows service command timed out.")
        }
        if (process.exitValue() != 0) throw IOException("AmneziaWG Windows service command failed.")
    }

    private fun runCaptured(executable: Path, arguments: List<String>): String {
        return BoundedProcessOutput.run(
            startProcess = {
                host.launch(ProcessBuilder(listOf(executable.toString()) + arguments).redirectErrorStream(true))
            },
            timeoutMillis = TimeUnit.SECONDS.toMillis(COMMAND_TIMEOUT_SECONDS),
            maximumOutputBytes = MAX_COMMAND_OUTPUT_BYTES,
        )
    }

    private fun deleteTree(root: Path, serviceRuntimeRoot: Path) {
        val runtimeRoot = serviceRuntimeRoot.toAbsolutePath().normalize()
        val tunnelDirectory = root.toAbsolutePath().normalize()
        val tunnelName = tunnelDirectory.fileName.toString()
        require(tunnelName.matches(Regex("ozero[A-Za-z0-9]{9}"))) {
            "The Windows WARP cleanup directory identity is invalid."
        }
        require(tunnelDirectory.parent == runtimeRoot) {
            "The Windows WARP cleanup directory escaped its fixed service directory."
        }
        if (!Files.exists(tunnelDirectory, LinkOption.NOFOLLOW_LINKS)) return
        requireSecureDirectory(runtimeRoot)
        requireSecureDirectory(tunnelDirectory)
        WindowsWarpRuntimeTreeCleaner(
            runtimeRoot,
            tunnelDirectory,
            assertTunnelUnregistered = { assertTunnelUnregistered(tunnelName) },
            requireSecureDirectory = ::requireSecureDirectory,
            attributesFor = host.attributes,
            deleteNative = host.delete,
        ).delete()
    }

    private fun assertTunnelUnregistered(tunnelName: String) {
        check(
            WindowsAmneziaWarpServiceIdentity.names(tunnelName).all {
                host.query(it) == null
            },
        ) {
            "AmneziaWG tunnel service must be unregistered before runtime cleanup."
        }
    }

    class WindowsAmneziaWarpSession internal constructor(
        private val tunnelName: String,
        private val recover: (String) -> Unit,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            recover(tunnelName)
            closed = true
        }
    }

    private companion object {
        const val EXE_RESOURCE = "/native/warp/windows-x86_64/amneziawg.exe"
        const val WINTUN_RESOURCE = "/native/warp/windows-x86_64/wintun.dll"
        const val MANIFEST_RESOURCE = "/native/warp/windows-x86_64/source-manifest.json"
        const val EXE_FILE = "amneziawg.exe"
        const val WINTUN_FILE = "wintun.dll"
        const val MAX_EXE_BYTES = 128 * 1024 * 1024
        const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 16 * 1024
        const val MAX_CONFIG_CHARS = 65_536
        const val MAX_CONFIG_BYTES = 128 * 1024
        const val MAX_COMMAND_OUTPUT_BYTES = 16 * 1024
        const val CRYPTPROTECT_LOCAL_MACHINE = 0x4
        const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
        const val COMMAND_TIMEOUT_SECONDS = 60L
        const val SERVICE_PROCESS_EXIT_TIMEOUT_MILLIS = 5_000

        fun runCommand(executable: Path, directory: Path, vararg arguments: String) =
            WindowsAmneziaWarpSessionProvider().runCommand(executable, directory, *arguments)

        fun deleteTree(path: Path) {
            val provider = WindowsAmneziaWarpSessionProvider()
            provider.deleteTree(path, serviceRuntimeRootPath())
        }
    }
}
