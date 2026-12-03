package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Uses the pinned official AmneziaWG Windows service and Wintun driver. */
class WindowsAmneziaWarpSessionProvider {
    /** Installs a tunnel from the service-owned runtime. This API is called only inside the LocalSystem broker. */
    internal fun installServiceTunnel(configIni: String, tunnelName: String): WindowsAmneziaWarpSession {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "The official AmneziaWG service provider can run only on Windows."
        }
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The service-owned WARP tunnel name is invalid."
        }
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        val root = serviceRuntimeRoot(create = true)
        require(tunnelServiceNames(tunnelName).none { queryWindowsServiceBinaryPath(it) != null }) {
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
            return WindowsAmneziaWarpSession(tunnelName)
        } catch (failure: Throwable) {
            if (installAttempted) {
                runCatching { recoverServiceTunnel(tunnelName) }.onFailure {
                    failure.addSuppressed(it)
                    throw IOException("AmneziaWG installation failed and service cleanup remains pending.", failure)
                }
            }
            runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
            if (failure is IOException || failure is IllegalArgumentException) throw failure
            throw IOException("The official AmneziaWG Windows tunnel service could not be started.", failure)
        }
    }

    /** Recovery is idempotent across a crash after SCM removal but before the journal was cleared. */
    internal fun recoverServiceTunnel(tunnelName: String) {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "The official AmneziaWG service provider can run only on Windows."
        }
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The service-owned WARP tunnel name is invalid."
        }
        val root = serviceRuntimeRoot(create = false)
        val directory = root.resolve(tunnelName)
        require(directory.normalize().parent == root.normalize()) {
            "The Windows WARP runtime escaped its fixed service directory."
        }
        val executable = directory.resolve(EXE_FILE)
        val serviceNames = tunnelServiceNames(tunnelName).mapNotNull { name ->
            queryWindowsServiceBinaryPath(name)?.let { name to it }
        }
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
            restrictDirectoryAcl(directory)
            requireSecureDirectory(root)
            requireSecureDirectory(directory)
            require(!Files.isSymbolicLink(executable) && Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS)) {
                "The Windows WARP runtime executable is unsafe."
            }
            runCommand(executable, directory, "/uninstalltunnelservice", tunnelName)
            check(tunnelServiceNames(tunnelName).all { queryWindowsServiceBinaryPath(it) == null }) {
                "AmneziaWG tunnel service remained installed after cleanup."
            }
        }
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                "The Windows WARP runtime directory is unsafe."
            }
            deleteTree(directory)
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
        val systemRoot = System.getenv("SystemRoot") ?: throw IOException("SystemRoot is unavailable.")
        val system32 = Path.of(systemRoot, "System32")
        val whoami = system32.resolve("whoami.exe")
        val icacls = system32.resolve("icacls.exe")
        if (!Files.isRegularFile(whoami) || !Files.isRegularFile(icacls)) {
            throw IOException("Windows ACL tools are unavailable.")
        }
        val sidOutput = runCaptured(whoami, "/user", "/fo", "csv", "/nh")
        val sid = Regex("S-1-(?:[0-9]+-){2,14}[0-9]+")
            .find(sidOutput)?.value
            ?: throw IOException("Could not identify the current Windows user for the runtime ACL.")
        runCaptured(
            icacls,
            directory.toAbsolutePath().toString(),
            "/reset",
            "/inheritance:r",
            "/grant:r",
            "*$sid:(OI)(CI)F",
            "*S-1-5-18:(OI)(CI)F",
            "*S-1-5-32-544:(OI)(CI)F",
        )
        runCaptured(icacls, directory.toAbsolutePath().toString(), "/verify")
        requireSecureDirectory(directory)
    }

    private fun serviceRuntimeRoot(create: Boolean): Path {
        val programData = Path.of(System.getenv("ProgramData") ?: throw IOException("ProgramData is unavailable."))
            .toAbsolutePath().normalize()
        val appRoot = programData.resolve("Ozero")
        val root = appRoot.resolve("WarpRuntime").normalize()
        require(root.startsWith(programData) && root.parent == appRoot) {
            "The Windows WARP service runtime escaped ProgramData."
        }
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
        val kernel = NativeLibrary.getInstance("kernel32")
        try {
            val attributes = kernel.getFunction("GetFileAttributesW", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(WString(path.toAbsolutePath().normalize().toString())))
            require(attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_REPARSE_POINT == 0) {
                "The Windows WARP service path is a reparse point or is unavailable."
            }
        } finally {
            kernel.dispose()
        }
    }

    private fun tunnelServiceNames(name: String): List<String> = listOf("AmneziaWG\$$name", "WireGuardTunnel\$$name")

    private fun queryWindowsServiceBinaryPath(name: String): String? {
        require(
            (name.startsWith("AmneziaWG\$") || name.startsWith("WireGuardTunnel\$")) &&
                name.substringAfterLast('\$').matches(Regex("ozero[A-Za-z0-9]{9}")),
        ) {
            "Invalid AmneziaWG service identity."
        }
        val advapi = NativeLibrary.getInstance("advapi32")
        var manager: Pointer? = null
        var service: Pointer? = null
        try {
            manager = advapi.getFunction("OpenSCManagerW", Function.ALT_CONVENTION)
                .invokePointer(arrayOf(Pointer.NULL, Pointer.NULL, SC_MANAGER_CONNECT))
            if (manager == null || Pointer.nativeValue(manager) == 0L) {
                throw IOException("Windows Service Control Manager could not be opened.")
            }
            service = advapi.getFunction("OpenServiceW", Function.ALT_CONVENTION)
                .invokePointer(arrayOf(manager, WString(name), SERVICE_QUERY_CONFIG))
            if (service == null || Pointer.nativeValue(service) == 0L) {
                if (Native.getLastError() == ERROR_SERVICE_DOES_NOT_EXIST) return null
                throw IOException("Windows tunnel service identity could not be queried.")
            }
            val requiredBytes = Memory(Integer.BYTES.toLong())
            advapi.getFunction("QueryServiceConfigW", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(service, Pointer.NULL, 0, requiredBytes))
            val size = requiredBytes.getInt(0)
            if (size !in 1..MAX_SERVICE_CONFIG_BYTES) {
                throw IOException("Windows tunnel service configuration size is invalid.")
            }
            val buffer = Memory(size.toLong())
            check(
                advapi.getFunction("QueryServiceConfigW", Function.ALT_CONVENTION)
                    .invokeInt(arrayOf(service, buffer, size, requiredBytes)) != 0,
            ) { "Windows tunnel service configuration could not be read." }
            val config = ServiceConfig(buffer).also { it.read() }
            return config.binaryPath?.getWideString(0)
                ?: throw IOException("Windows tunnel service binary path is missing.")
        } finally {
            service?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                advapi.getFunction("CloseServiceHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(it))
            }
            manager?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                advapi.getFunction("CloseServiceHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(it))
            }
            advapi.dispose()
        }
    }

    internal fun isOwnedServiceBinary(binaryPath: String, expectedExecutable: Path): Boolean {
        val command = binaryPath.trim()
        val executable = if (command.startsWith('"')) {
            command.substring(1).substringBefore('"')
        } else {
            command.substringBefore(' ')
        }
        return runCatching {
            Path.of(executable).toAbsolutePath().normalize() == expectedExecutable.toAbsolutePath().normalize()
        }
            .getOrDefault(false)
    }

    private fun protectForMachine(plaintext: ByteArray, name: String): ByteArray {
        require(plaintext.isNotEmpty())
        val inputMemory = Memory(plaintext.size.toLong()).apply { write(0, plaintext, 0, plaintext.size) }
        val input = DataBlob().apply {
            cbData = plaintext.size
            pbData = inputMemory
            write()
        }
        val output = DataBlob().apply { write() }
        var crypt32: NativeLibrary? = null
        var kernel32: NativeLibrary? = null
        try {
            val cryptLibrary = NativeLibrary.getInstance("Crypt32").also { crypt32 = it }
            kernel32 = NativeLibrary.getInstance("Kernel32")
            val description = WString(name)
            val result = cryptLibrary.getFunction("CryptProtectData", Function.ALT_CONVENTION).invokeInt(
                arrayOf(
                    input,
                    description,
                    Pointer.NULL,
                    Pointer.NULL,
                    Pointer.NULL,
                    CRYPTPROTECT_LOCAL_MACHINE or CRYPTPROTECT_UI_FORBIDDEN,
                    output,
                ),
            )
            output.read()
            if (result == 0 || output.pbData == null || output.cbData !in 1..MAX_CONFIG_BYTES) {
                throw IOException("Windows machine DPAPI could not protect the WARP profile.")
            }
            return output.pbData!!.getByteArray(0, output.cbData)
        } finally {
            if (output.pbData != null) {
                runCatching {
                    kernel32?.getFunction("LocalFree", Function.ALT_CONVENTION)
                        ?.invokePointer(arrayOf(output.pbData))
                }
            }
            inputMemory.clear(plaintext.size.toLong())
            plaintext.fill(0)
            crypt32?.dispose()
            kernel32?.dispose()
        }
    }

    private fun readSourceManifest(): RuntimeIdentity {
        val source = readResource(MANIFEST_RESOURCE, MAX_MANIFEST_BYTES)
        val text = String(source, StandardCharsets.UTF_8).removePrefix("\uFEFF")
        val manifestFields = setOf(
            "runtime",
            "target",
            "source_commit",
            "go_version",
            "amneziawg_exe_sha256",
            "wintun_dll_sha256",
            "wintun_version",
            "wintun_archive_sha256",
        )
        val matches = Regex("\"([a-z_]+)\"\\s*:\\s*\"([^\"]+)\"").findAll(text).toList()
        val values = matches.associate { it.groupValues[1] to it.groupValues[2] }
        if (manifestFields.any { field -> matches.count { it.groupValues[1] == field } != 1 }) {
            throw IOException("The packaged AmneziaWG Windows manifest has duplicate or missing fields.")
        }
        require(values["runtime"] == "AmneziaWG" && values["target"] == "windows-x86_64") {
            "The packaged AmneziaWG Windows runtime target is invalid."
        }
        require(values["source_commit"] == WINDOWS_SOURCE_COMMIT) {
            "The packaged AmneziaWG Windows source revision is not pinned."
        }
        require(values["go_version"] == WINDOWS_GO_VERSION) {
            "The packaged AmneziaWG Windows Go toolchain is not pinned."
        }
        require(
            values["wintun_version"] == WINTUN_VERSION &&
                values["wintun_archive_sha256"] == WINTUN_ARCHIVE_SHA256
        ) {
            "The packaged Wintun source identity is not pinned."
        }
        val exe = values["amneziawg_exe_sha256"]
            ?: throw IOException("The AmneziaWG Windows binary hash is missing from its manifest.")
        val wintun = values["wintun_dll_sha256"]
            ?: throw IOException("The Wintun hash is missing from its manifest.")
        require(exe.matches(Regex("[0-9a-f]{64}")) && wintun.matches(Regex("[0-9a-f]{64}"))) {
            "The packaged AmneziaWG Windows runtime manifest is invalid."
        }
        return RuntimeIdentity(exe, wintun)
    }

    private fun readResource(name: String, maximumBytes: Int): ByteArray {
        val stream = javaClass.getResourceAsStream(name)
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
        val process = ProcessBuilder(executable.toAbsolutePath().toString(), *arguments)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("AmneziaWG Windows service command timed out.")
        }
        if (process.exitValue() != 0) throw IOException("AmneziaWG Windows service command failed.")
    }

    private fun runCaptured(executable: Path, vararg arguments: String): String {
        val process = ProcessBuilder(executable.toString(), *arguments).redirectErrorStream(true).start()
        val output = ByteArrayOutputStream()
        process.inputStream.use { input ->
            val buffer = ByteArray(1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() < MAX_COMMAND_OUTPUT_BYTES) {
                    output.write(buffer, 0, minOf(count, MAX_COMMAND_OUTPUT_BYTES - output.size()))
                }
            }
        }
        if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw IOException("A Windows system command failed.")
        }
        return String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private data class RuntimeIdentity(val exeSha256: String, val wintunSha256: String)

    class WindowsAmneziaWarpSession internal constructor(
        private val tunnelName: String,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            WindowsAmneziaWarpSessionProvider().recoverServiceTunnel(tunnelName)
            closed = true
        }
    }

    private class DataBlob : Structure() {
        @JvmField var cbData: Int = 0

        @JvmField var pbData: Pointer? = null
        override fun getFieldOrder(): List<String> = listOf("cbData", "pbData")
    }

    private companion object {
        const val WINDOWS_SOURCE_COMMIT = "800416d673d83ed90ede02ca2ccd3683fe107d12"
        const val WINDOWS_GO_VERSION = "go1.25.14"
        const val WINTUN_VERSION = "0.14.1"
        const val WINTUN_ARCHIVE_SHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"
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
        const val INVALID_FILE_ATTRIBUTES = -1
        const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
        const val SC_MANAGER_CONNECT = 0x0001
        const val SERVICE_QUERY_CONFIG = 0x0001
        const val ERROR_SERVICE_DOES_NOT_EXIST = 1060
        const val MAX_SERVICE_CONFIG_BYTES = 64 * 1024

        fun runCommand(executable: Path, directory: Path, vararg arguments: String) =
            WindowsAmneziaWarpSessionProvider().runCommand(executable, directory, *arguments)

        fun deleteTree(path: Path) = WindowsAmneziaWarpSessionProvider().deleteTree(path)
    }

    private class ServiceConfig(memory: Memory) : Structure(memory) {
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
}
