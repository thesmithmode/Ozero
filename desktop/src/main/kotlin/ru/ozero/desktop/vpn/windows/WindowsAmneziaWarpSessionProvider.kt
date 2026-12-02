package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal fun shouldActivateWindowsWarpRouteLease(routePlan: RoutePlan): Boolean = !routePlan.egressOnly

/** Uses the pinned official AmneziaWG Windows service and Wintun driver. */
class WindowsAmneziaWarpSessionProvider {
    @Volatile
    private var pendingCleanup: WindowsAmneziaWarpSession? = null

    fun takePendingCleanupSession(): WindowsAmneziaWarpSession? = pendingCleanup.also { pendingCleanup = null }

    fun start(configIni: String, routePlan: RoutePlan): WindowsAmneziaWarpSession {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "The official AmneziaWG service provider can run only on Windows."
        }
        require(routePlan.fwmark == null) { "Windows WARP must not use a Linux socket mark." }
        require(routePlan.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "The Windows WARP tunnel name is invalid."
        }
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        requireAdministrator()

        val binary = readResource(EXE_RESOURCE, MAX_EXE_BYTES)
        val wintun = readResource(WINTUN_RESOURCE, MAX_WINTUN_BYTES)
        val identities = readSourceManifest()
        verifySha256(binary, identities.exeSha256, "AmneziaWG Windows executable")
        verifySha256(wintun, identities.wintunSha256, "Wintun runtime")

        val directory = Files.createTempDirectory("ozero-warp-windows-")
        var installAttempted = false
        var tunnelName: String? = null
        var session: WindowsAmneziaWarpSession? = null
        try {
            restrictDirectoryAcl(directory)
            val executablePath = directory.resolve(EXE_FILE)
            Files.write(executablePath, binary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.write(
                directory.resolve(WINTUN_FILE),
                wintun,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )

            // AmneziaWG uses the encrypted config basename for both the service and Wintun alias.
            // Keep it identical to the interface name used by the Windows route plan.
            val name = routePlan.interfaceName
            tunnelName = name
            val externalRoutingConfig = withRoutingTableDisabled(configIni)
            val encryptedConfig = protectForMachine(
                externalRoutingConfig.toByteArray(StandardCharsets.UTF_8),
                name,
            )
            val configPath = directory.resolve("$name.conf.dpapi")
            try {
                Files.write(
                    configPath,
                    encryptedConfig,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                )
            } finally {
                encryptedConfig.fill(0)
            }

            installAttempted = true
            runCommand(executablePath, directory, "/installtunnelservice", configPath.toAbsolutePath().toString())
            val startedSession = WindowsAmneziaWarpSession(executablePath, directory, name)
            session = startedSession
            if (shouldActivateWindowsWarpRouteLease(routePlan)) {
                startedSession.retainRouteLease(WindowsRouteConfigurator().activate(routePlan))
            } else {
                WindowsRouteConfigurator().verifyEgressTarget(routePlan)
            }
            return startedSession
        } catch (failure: Throwable) {
            val activeSession = session
            if (activeSession != null) {
                (failure as? RouteConfigurationException)?.pendingCleanup?.let(activeSession::retainRouteLease)
                try {
                    activeSession.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    pendingCleanup = activeSession
                    throw IOException(
                        "AmneziaWG service startup failed and its tunnel/route cleanup must be retried.",
                        failure,
                    )
                }
            } else if (installAttempted && tunnelName != null) {
                try {
                    runCommand(directory.resolve(EXE_FILE), directory, "/uninstalltunnelservice", tunnelName)
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    pendingCleanup = WindowsAmneziaWarpSession(
                        directory.resolve(EXE_FILE),
                        directory,
                        tunnelName,
                    )
                    throw IOException(
                        "AmneziaWG service startup failed and its cleanup must be retried; the protected runtime files were retained.",
                        failure,
                    )
                }
            }
            if (activeSession == null) runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
            if (failure is IOException || failure is IllegalArgumentException) throw failure
            throw IOException("The official AmneziaWG Windows tunnel service could not be started.", failure)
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
            "/inheritance:r",
            "/grant:r",
            "*$sid:(OI)(CI)F",
            "*S-1-5-18:(OI)(CI)F",
            "*S-1-5-32-544:(OI)(CI)F",
        )
    }

    private fun requireAdministrator() {
        val shell32 = NativeLibrary.getInstance("shell32")
        val isAdministrator = try {
            shell32.getFunction("IsUserAnAdmin", Function.ALT_CONVENTION)
                .invokeInt(emptyArray()) != 0
        } finally {
            shell32.dispose()
        }
        if (!isAdministrator) {
            throw IllegalStateException("The privileged Windows VPN service required to start WARP is not installed.")
        }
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
        private val executable: Path,
        private val directory: Path,
        private val tunnelName: String,
    ) : AutoCloseable {
        private var closed = false
        private var serviceRemoved = false
        private var routeLease: AutoCloseable? = null

        @Synchronized
        internal fun retainRouteLease(lease: AutoCloseable) {
            check(routeLease == null) { "A Windows WARP route lease is already attached" }
            routeLease = lease
        }

        @Synchronized
        override fun close() {
            if (closed) return
            if (!serviceRemoved) {
                runCommand(executable, directory, "/uninstalltunnelservice", tunnelName)
                serviceRemoved = true
            }
            routeLease?.close()
            routeLease = null
            deleteTree(directory)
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

        fun runCommand(executable: Path, directory: Path, vararg arguments: String) =
            WindowsAmneziaWarpSessionProvider().runCommand(executable, directory, *arguments)

        fun deleteTree(path: Path) = WindowsAmneziaWarpSessionProvider().deleteTree(path)
    }
}
