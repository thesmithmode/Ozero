package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.WString
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal class WindowsHevTunnelServiceBackend(
    private val onNativeFailure: (Throwable) -> Unit = {},
    private val isWindowsHost: () -> Boolean = {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    },
    private val runtimeProvider: () -> ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity = HevRuntimeResolver::current,
    private val runtimeRootProvider: ((Boolean) -> Path)? = null,
    private val securePath: ((Path) -> Unit)? = null,
    private val restrictAcl: ((Path) -> Unit)? = null,
    private val resourceReader: ((String, Int) -> ByteArray)? = null,
    private val processStarter: (Path, Path, Path) -> WindowsHevServiceProcess = { executable, config, directory ->
        WindowsHevJobProcess.start(executable, config, directory)
    },
    private val treeDeleter: ((Path) -> Unit)? = null,
    private val environment: (String) -> String? = System::getenv,
    private val processes: () -> java.util.stream.Stream<ProcessHandle> = ProcessHandle::allProcesses,
    private val directoryAttributes: (Path) -> Int = { path ->
        WindowsSystemLibraries.kernel32.getFunction("GetFileAttributesW", Function.ALT_CONVENTION)
            .invokeInt(arrayOf(WString(path.toAbsolutePath().normalize().toString())))
    },
    private val executeAcl: (List<String>) -> WindowsCommandResult = { command ->
        awaitWindowsCommand(ProcessBuilder(command).redirectErrorStream(true).start(), 10_000)
    },
) : WindowsHevTunnelBackend {
    private val classifierCreation by lazy { WindowsSystemOwnedCreation() }
    private val classifierSecurity = WindowsClassifierRuntimeSecurity(
        environment, ::requireSecureDirectory,
    ) { executable, directory, message, args -> runIcacls(executable, directory, message, args.toList()) }

    /** Stages only the pinned Wintun DLL in the same protected, recoverable service runtime root. */
    internal fun stagePacketWintun(
        leaseId: java.util.UUID,
        onStage: (WindowsPacketStartupStage) -> Unit = {},
    ): WindowsStagedWintun {
        fun report(stage: WindowsPacketStartupStage) {
            runCatching { onStage(stage) }
        }
        check(isWindowsHost()) { "Windows packet tunnel backend is available only on Windows" }
        val runtime = runtimeProvider()
        require(runtime.platform == HevRuntimePlatform.WINDOWS_X86_64) { "Unsupported Wintun runtime" }
        val directory = (runtimeRootProvider ?: ::serviceRuntimeRoot)(true).resolve(leaseId.toString())
        Files.createDirectory(directory)
        report(WindowsPacketStartupStage.PACKET_RUNTIME_DIRECTORY_CREATED)
        val staged = WindowsStagedWintun(directory.resolve(WINTUN_FILE)) {
            deletePacketWintunWithRetry(directory.resolve(WINTUN_FILE)) {
                (treeDeleter ?: ::deleteTree)(directory)
            }
        }
        try {
            (restrictAcl ?: ::restrictDirectoryAcl)(directory)
            (securePath ?: ::requireSecureDirectory)(directory)
            report(WindowsPacketStartupStage.PACKET_RUNTIME_PROTECTED)
            val wintun = (resourceReader ?: ::readResource)(WINTUN_RESOURCE, MAX_WINTUN_BYTES)
            report(WindowsPacketStartupStage.PACKET_RUNTIME_READ)
            verifySha256(wintun, requireNotNull(runtime.wintunDllSha256), "Wintun runtime")
            report(WindowsPacketStartupStage.PACKET_RUNTIME_HASH_VERIFIED)
            Files.write(staged.dll, wintun, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            (securePath ?: ::requireSecureDirectory)(directory)
            return staged
        } catch (failure: Throwable) {
            try {
                staged.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw WindowsPacketStartFailure(staged, failure)
            }
            throw failure
        }
    }

    /** Uses the already protected Ozero parent; users receive read/execute only on their classifier. */
    internal fun classifierRuntimeStager(): WindowsDirectClassifierRuntimeStager = WindowsDirectClassifierRuntimeStager(
        prepareRoot = {
            val programData = environment("ProgramData") ?: throw IOException("ProgramData is unavailable")
            val parent = Path.of(programData, "Ozero").toAbsolutePath().normalize()
            requireSecureDirectory(checkNotNull(parent.parent))
            secureDirectory(parent, create = true)
            classifierSecurity.requireDirectory(parent)
            val root = parent.resolve("ClassifierRuntime")
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) classifierCreation.createDirectory(root)
            classifierSecurity.requireDirectory(root)
            restrictDirectoryAcl(root)
            classifierSecurity.grantRead(root, "S-1-5-11", inherit = false)
            classifierSecurity.requireDirectory(root)
            root
        },
        createDirectory = { classifierCreation.createDirectory(it) },
        createFile = { classifierCreation.createFile(it) },
        protectSession = { directory, sid ->
            requireSecureDirectory(directory)
            restrictDirectoryAcl(directory)
            classifierSecurity.grantRead(directory, sid, inherit = true)
            classifierSecurity.requireDirectory(directory)
        },
        verifyDirectory = classifierSecurity::requireDirectory,
        openResource = { name ->
            javaClass.getResourceAsStream(name) ?: throw IOException("Bundled classifier resource is missing")
        },
        verifyFile = { path, digest ->
            classifierSecurity.requireFile(path)
            WindowsLockedClassifierFile.matches(path, digest)
        },
        deleteTree = ::deleteTree,
        existingRoot = {
            val programData = environment("ProgramData") ?: throw IOException("ProgramData is unavailable")
            val parent = Path.of(programData, "Ozero").toAbsolutePath().normalize()
            val root = parent.resolve("ClassifierRuntime")
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                null
            } else {
                requireSecureDirectory(checkNotNull(parent.parent))
                classifierSecurity.requireDirectory(parent)
                classifierSecurity.requireDirectory(root)
                root
            }
        },
    )

    override fun recoverBeforeNetworkRestoration() {
        check(isWindowsHost()) {
            "Windows HEV recovery is available only on Windows"
        }
        val root = serviceRuntimeRoot(create = false)
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(root).use { entries ->
            entries.forEach { directory ->
                require(directory.fileName.toString().matches(Regex("[0-9a-fA-F-]{36}"))) {
                    "Unexpected directory in service-owned HEV runtime"
                }
                requireSecureDirectory(directory)
                val executable = directory.resolve(HEV_FILE)
                if (Files.exists(executable, LinkOption.NOFOLLOW_LINKS)) {
                    require(
                        !Files.isSymbolicLink(executable) &&
                            Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS),
                    ) {
                        "Orphaned HEV executable path is unsafe"
                    }
                }
                val executablePath = executable.toAbsolutePath().normalize().toString()
                val orphaned = processes().filter { candidate ->
                    candidate.info().command().orElse("").let { command ->
                        command.isNotEmpty() && command.equals(executablePath, ignoreCase = true)
                    }
                }.toList()
                orphaned.forEach { child ->
                    child.destroyForcibly()
                    try {
                        child.onExit().get(5, TimeUnit.SECONDS)
                    } catch (failure: Exception) {
                        throw IOException(
                            "A service-owned HEV child could not be recovered before route restoration",
                            failure,
                        )
                    }
                }
                deleteTree(directory)
            }
        }
    }

    override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess {
        check(isWindowsHost()) {
            "Windows HEV service backend is available only on Windows"
        }
        val runtime = runtimeProvider()
        validateStartRequest(request, runtime)
        val directory = (runtimeRootProvider ?: ::serviceRuntimeRoot)(true).resolve(request.leaseId.toString())
        Files.createDirectory(directory)
        var process: WindowsHevServiceProcess? = null
        try {
            (restrictAcl ?: ::restrictDirectoryAcl)(directory)
            (securePath ?: ::requireSecureDirectory)(directory)
            val executable = (resourceReader ?: ::readResource)(HEV_RESOURCE, MAX_EXE_BYTES)
            val wintun = (resourceReader ?: ::readResource)(WINTUN_RESOURCE, MAX_WINTUN_BYTES)
            verifySha256(executable, runtime.executableSha256, "HEV executable")
            verifySha256(wintun, requireNotNull(runtime.wintunDllSha256), "Wintun runtime")
            val executablePath = directory.resolve(HEV_FILE)
            val configPath = directory.resolve(CONFIG_FILE)
            Files.write(executablePath, executable, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.write(directory.resolve(WINTUN_FILE), wintun, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.writeString(
                configPath,
                buildYaml(request),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            (securePath ?: ::requireSecureDirectory)(directory)
            val handle = processStarter(executablePath, configPath, directory)
            process = handle
            if (handle.awaitExit(request.startupGraceMillis)) {
                throw IOException(
                    nativeExitMessage("HEV exited during service startup with code ${handle.exitCodeOrNull()}", handle),
                )
            }
            check(handle.isAlive()) { "HEV process did not remain alive after service startup" }
            return ServiceProcess(handle, directory).also { process = null }
        } catch (failure: Throwable) {
            var retainedProcess = process
            process?.let { active ->
                val stopped = !active.isAlive()
                val nativeFailure = if (stopped) {
                    IOException(nativeExitMessage(failure.message ?: "HEV exited during startup", active), failure)
                } else {
                    failure
                }
                if (stopped) {
                    failure.addSuppressed(nativeFailure)
                    runCatching { onNativeFailure(nativeFailure) }
                }
                try {
                    active.close()
                    retainedProcess = null
                } catch (cleanupFailure: Throwable) {
                    val retained = WindowsHevStartFailure(ServiceProcess(active, directory), failure)
                    retained.addSuppressed(cleanupFailure)
                    throw retained
                }
            }
            if (retainedProcess == null) {
                runCatching { (treeDeleter ?: ::deleteTree)(directory) }.onFailure(failure::addSuppressed)
            }
            if (failure is IllegalArgumentException || failure is IOException) {
                throw failure
            }
            throw IOException("Service-owned HEV startup failed", failure)
        }
    }

    private fun nativeExitMessage(prefix: String, process: WindowsHevServiceProcess): String {
        val tail = process.diagnosticTail().trim().takeLast(MAX_DIAGNOSTIC_CHARS)
        return if (tail.isEmpty()) prefix else "$prefix; native output: $tail"
    }

    internal fun validateStartRequest(
        request: WindowsNetworkBrokerProtocol.Request.StartHev,
        runtime: ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity,
    ) {
        require(request.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")))
        require(runtime.platform == HevRuntimePlatform.WINDOWS_X86_64)
    }

    internal fun buildYaml(request: WindowsNetworkBrokerProtocol.Request.StartHev): String = buildString {
        append("tunnel:\n")
        append("  name: ").append(yamlQuote(request.interfaceName)).append('\n')
        append("  mtu: ").append(request.mtu).append('\n')
        append("  ipv4: ").append(yamlQuote(request.ipv4Address)).append('\n')
        request.ipv6Address?.let { append("  ipv6: ").append(yamlQuote(it)).append('\n') }
        append("misc:\n")
        append("  task-stack-size: 81920\n")
        append("  wintun-ring-capacity: ").append(request.wintunRingCapacityBytes).append('\n')
        append("socks5:\n")
        append("  address: ").append(yamlQuote(request.proxyHost)).append('\n')
        append("  port: ").append(request.proxyPort).append('\n')
        append("  udp: ").append(if (request.udpMode) "udp" else "tcp").append('\n')
        request.socksCredentials?.let { credentials ->
            append("  username: ").append(yamlQuote(credentials.username)).append('\n')
            append("  password: ").append(yamlQuote(credentials.password)).append('\n')
        }
    }

    private fun yamlQuote(value: String): String = "'${value.replace("'", "''")}'"

    private fun serviceRuntimeRoot(create: Boolean): Path {
        val programData = Path.of(environment("ProgramData") ?: throw IOException("ProgramData is unavailable."))
            .toAbsolutePath().normalize()
        val appRoot = programData.resolve("Ozero")
        val root = appRoot.resolve("HevRuntime")
        require(root.normalize().parent == appRoot && appRoot.parent == programData) {
            "HEV runtime escaped ProgramData"
        }
        requireSecureDirectory(programData)
        secureDirectory(appRoot, create)
        secureDirectory(root, create)
        return root
    }

    private fun secureDirectory(path: Path, create: Boolean) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!create) return
            Files.createDirectory(path)
        }
        requireSecureDirectory(path)
        restrictDirectoryAcl(path)
        requireSecureDirectory(path)
    }

    private fun restrictDirectoryAcl(directory: Path) {
        requireSecureDirectory(directory)
        val systemRoot = environment("SystemRoot") ?: throw IOException("SystemRoot is unavailable.")
        val icacls = Path.of(systemRoot, "System32", "icacls.exe")
        runIcacls(icacls, directory, "Could not reset HEV service runtime ACL", listOf("/reset"))
        runIcacls(
            icacls,
            directory,
            "Could not protect HEV service runtime ACL",
            listOf("/inheritance:r", "/grant:r", "*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F"),
        )
        runIcacls(icacls, directory, "HEV service runtime ACL verification failed", listOf("/verify"))
    }

    private fun runIcacls(icacls: Path, directory: Path, failureMessage: String, arguments: List<String>) {
        val result = executeAcl(listOf(icacls.toString(), directory.toAbsolutePath().toString()) + arguments)
        check(result.completed && result.terminated && result.exitCode == 0) {
            when {
                !result.terminated -> "$failureMessage: process remained alive after forced termination"
                !result.completed -> "$failureMessage: process timed out"
                else -> "$failureMessage: ${result.output}"
            }
        }
    }

    private fun requireSecureDirectory(path: Path) {
        require(!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            "HEV service runtime path is not a plain directory"
        }
        val attributes = directoryAttributes(path)
        require(attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_REPARSE_POINT == 0) {
            "HEV service runtime path is a reparse point or unavailable"
        }
    }

    internal fun readResource(resource: String, maximumBytes: Int): ByteArray {
        val stream = javaClass.getResourceAsStream(resource) ?: throw IOException("Packaged HEV resource is missing")
        return stream.use { readResource(it, maximumBytes) }
    }

    internal fun readResource(input: InputStream, maximumBytes: Int): ByteArray {
        require(maximumBytes > 0) { "Packaged HEV resource size limit must be positive" }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maximumBytes) { "Packaged HEV resource exceeds its size limit" }
            output.write(buffer, 0, count)
        }
        require(total > 0) { "Packaged HEV resource is empty" }
        return output.toByteArray()
    }

    internal fun verifySha256(bytes: ByteArray, expected: String, name: String) {
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (actual != expected) throw IOException("$name SHA-256 did not match the pinned identity")
    }

    internal fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        require(!Files.isSymbolicLink(path)) { "Refusing to delete a reparse runtime path" }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { entries ->
                entries.forEach(::deleteTree)
            }
        }
        Files.deleteIfExists(path)
    }

    private inner class ServiceProcess(
        private val process: WindowsHevServiceProcess,
        private val runtimeDirectory: Path,
    ) : WindowsHevServiceProcess {
        override fun isAlive(): Boolean = process.isAlive()
        override fun awaitExit(timeoutMillis: Long): Boolean = process.awaitExit(timeoutMillis)
        override fun exitCodeOrNull(): Int? = process.exitCodeOrNull()
        override fun diagnosticTail(): String = process.diagnosticTail()

        @Synchronized
        override fun close() {
            process.close()
            (treeDeleter ?: ::deleteTree)(runtimeDirectory)
        }
    }

    private companion object {
        const val HEV_RESOURCE = "/native/windows-x86_64/hev-socks5-tunnel.exe"
        const val WINTUN_RESOURCE = "/native/windows-x86_64/wintun.dll"
        const val HEV_FILE = "hev-socks5-tunnel.exe"
        const val WINTUN_FILE = "wintun.dll"
        const val CONFIG_FILE = "hev.yaml"
        const val MAX_EXE_BYTES = 64 * 1024 * 1024
        const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
        const val STOP_GRACE_SECONDS = 3L
        const val MAX_DIAGNOSTIC_CHARS = 4_096
        const val INVALID_FILE_ATTRIBUTES = -1
        const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
    }
}

/** Wintun can briefly retain its DLL while its own asynchronous device cleanup finishes. */
internal fun deletePacketWintunWithRetry(
    dll: Path,
    pause: () -> Unit = { Thread.sleep(250) },
    delete: () -> Unit,
) {
    repeat(20) { attempt ->
        try {
            delete()
            return
        } catch (failure: AccessDeniedException) {
            val failedPath = failure.file?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
            if (failedPath != dll.toAbsolutePath().normalize() || attempt == 19) throw failure
            try {
                pause()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                failure.addSuppressed(interrupted)
                throw failure
            }
        }
    }
}

internal class WindowsStagedWintun(val dll: Path, private val delete: () -> Unit) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        delete()
        closed = true
    }
}

internal data class WindowsCommandResult(
    val completed: Boolean,
    val terminated: Boolean,
    val exitCode: Int?,
    val output: String,
)

internal fun awaitWindowsCommand(process: Process, timeoutMillis: Long): WindowsCommandResult {
    require(timeoutMillis > 0) { "Process timeout must be positive" }
    val capturedOutput = ByteArrayOutputStream()
    val outputReader = Thread({
        runCatching {
            process.inputStream.use { input ->
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val remaining = MAX_WINDOWS_COMMAND_OUTPUT_BYTES - capturedOutput.size()
                    if (remaining > 0) capturedOutput.write(buffer, 0, minOf(count, remaining))
                }
            }
        }
    }, "ozero-windows-command-output").apply {
        isDaemon = true
        start()
    }
    val completed = try {
        process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (interrupted: InterruptedException) {
        forceStopWindowsCommand(process)
        runCatching { process.inputStream.close() }
        outputReader.interrupt()
        Thread.currentThread().interrupt()
        throw interrupted
    }
    val terminated = if (completed) {
        !process.isAlive
    } else {
        forceStopWindowsCommand(process)
    }
    try {
        outputReader.join(if (completed) 1_000 else 100)
    } catch (interrupted: InterruptedException) {
        process.destroyForcibly()
        runCatching { process.inputStream.close() }
        outputReader.interrupt()
        Thread.currentThread().interrupt()
        throw interrupted
    }
    if (outputReader.isAlive) {
        runCatching { process.inputStream.close() }
        outputReader.interrupt()
    }
    val exitCode = if (completed) runCatching { process.exitValue() }.getOrNull() else null
    return WindowsCommandResult(
        completed = completed,
        terminated = terminated,
        exitCode = exitCode,
        output = capturedOutput.toString(StandardCharsets.UTF_8).take(MAX_WINDOWS_COMMAND_OUTPUT_BYTES),
    )
}

private fun forceStopWindowsCommand(process: Process): Boolean {
    runCatching { process.destroyForcibly() }
    runCatching { process.waitFor(FORCE_STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
    return !process.isAlive
}

private const val MAX_WINDOWS_COMMAND_OUTPUT_BYTES = 1_024
private const val FORCE_STOP_TIMEOUT_MILLIS = 1_000L
