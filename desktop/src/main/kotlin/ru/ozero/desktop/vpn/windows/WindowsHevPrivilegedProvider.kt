package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

class WindowsHevPrivilegedProvider : HevPrivilegedProvider {
    override fun start(request: HevPrivilegedStartRequest): HevProcessHandle {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows HEV provider can run only on Windows"
        }
        validateRequest(request)
        requireAdministrator()

        val executable = readClasspathResource(HEV_RESOURCE, MAX_EXECUTABLE_BYTES)
        val wintun = readClasspathResource(WINTUN_RESOURCE, MAX_WINTUN_BYTES)
        verifySha256(executable, request.runtime.executableSha256, "HEV executable")
        verifySha256(wintun, request.runtime.wintunDllSha256!!, "Wintun DLL")

        val runtimeDirectory = Files.createTempDirectory("ozero-hev-windows-")
        var process: Process? = null
        var handle: WindowsHevProcessHandle? = null
        try {
            val executablePath = runtimeDirectory.resolve(HEV_FILE)
            val wintunPath = runtimeDirectory.resolve(WINTUN_FILE)
            val configPath = runtimeDirectory.resolve(CONFIG_FILE)
            Files.write(executablePath, executable, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.write(wintunPath, wintun, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            Files.writeString(
                configPath,
                buildYaml(request),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )

            val started = ProcessBuilder(
                executablePath.toAbsolutePath().toString(),
                "-c",
                configPath.toAbsolutePath().toString(),
            )
                .directory(runtimeDirectory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            process = started
            started.outputStream.close()
            val startedHandle = WindowsHevProcessHandle(started, runtimeDirectory)
            handle = startedHandle
            if (startedHandle.awaitExit(request.tunnel.startupGraceMillis)) {
                throw IOException("HEV exited during startup with code " + startedHandle.exitCodeOrNull())
            }
            if (!startedHandle.isAlive()) {
                throw IOException("HEV did not remain alive after startup")
            }
            return startedHandle
        } catch (failure: Throwable) {
            handle?.let { runCatching { it.close() }.onFailure(failure::addSuppressed) }
            if (handle == null) {
                process?.let { stopProcess(it, failure) }
                runCatching { deleteTree(runtimeDirectory) }.onFailure(failure::addSuppressed)
            }
            throw failure
        }
    }

    private fun validateRequest(request: HevPrivilegedStartRequest) {
        require(request.runtime.version == SUPPORTED_VERSION) {
            "Unsupported HEV runtime version"
        }
        require(request.runtime.platform == HevRuntimePlatform.WINDOWS_X86_64) {
            "Windows HEV provider requires the Windows x64 runtime"
        }
        require(request.runtime.executableSha256 == EXPECTED_EXE_SHA256) {
            "HEV executable SHA-256 identity is not pinned"
        }
        require(request.runtime.wintunDllSha256 == EXPECTED_WINTUN_SHA256) {
            "Wintun DLL SHA-256 identity is not pinned"
        }
        require(request.socketMark == null) {
            "Windows HEV request must not specify a Linux socket mark"
        }

        val tunnel = request.tunnel
        require(tunnel.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "Tunnel interface name is not valid for the Windows HEV adapter"
        }
        require(tunnel.mtu in 576..9000) { "HEV tunnel MTU is outside the supported range" }
        require(isIpv4Literal(tunnel.ipv4Address)) { "HEV tunnel IPv4 address must be numeric" }
        require(tunnel.ipv6Address == null || isIpv6Literal(tunnel.ipv6Address)) {
            "HEV tunnel IPv6 address must be numeric"
        }
        require(
            tunnel.wintunRingCapacityBytes in 131_072L..67_108_864L &&
                tunnel.wintunRingCapacityBytes and (tunnel.wintunRingCapacityBytes - 1L) == 0L
        ) {
            "Wintun ring capacity is outside the supported range"
        }
        require(tunnel.startupGraceMillis in 0L..5_000L) {
            "HEV startup grace is outside the supported range"
        }

        val endpoint = request.proxyEndpoint
        require(
            endpoint.host == "::1" ||
                (isIpv4Literal(endpoint.host) && endpoint.host.substringBefore('.').toInt() == 127)
        ) {
            "HEV SOCKS endpoint must be a numeric loopback address"
        }
        require(endpoint.port in 1..65_535) { "HEV SOCKS port is outside the supported range" }
    }

    private fun requireAdministrator() {
        val shell32 = try {
            NativeLibrary.getInstance("shell32")
        } catch (failure: Throwable) {
            throw WindowsHevProviderException(
                "Cannot verify the Windows administrator token with shell32!IsUserAnAdmin",
                failure,
            )
        }
        val isAdministrator = try {
            shell32.getFunction("IsUserAnAdmin", Function.ALT_CONVENTION).invokeInt(emptyArray()) != 0
        } catch (failure: Throwable) {
            throw WindowsHevProviderException(
                "Cannot verify the Windows administrator token with shell32!IsUserAnAdmin",
                failure,
            )
        } finally {
            shell32.dispose()
        }
        if (!isAdministrator) {
            throw WindowsHevProviderException(
                "Run Ozero as Administrator before starting HEV. This provider does not relaunch or elevate the application.",
            )
        }
    }

    private fun buildYaml(request: HevPrivilegedStartRequest): String = buildString {
        val tunnel = request.tunnel
        append("tunnel:\n")
        append("  mtu: ").append(tunnel.mtu).append('\n')
        append("  ipv4: ").append(yamlQuote(tunnel.ipv4Address)).append('\n')
        tunnel.ipv6Address?.let {
            append("  ipv6: ").append(yamlQuote(it)).append('\n')
        }
        append("  wintun:\n")
        append("    interface_name: ").append(yamlQuote(tunnel.interfaceName)).append('\n')
        append("    ring_capacity: ").append(tunnel.wintunRingCapacityBytes).append('\n')
        append("misc:\n")
        append("  task-stack-size: 81920\n")
        append("socks5:\n")
        append("  address: ").append(yamlQuote(request.proxyEndpoint.host)).append('\n')
        append("  port: ").append(request.proxyEndpoint.port).append('\n')
        append("  udp: ").append(tunnel.udpMode.yamlValue).append('\n')
    }

    private fun yamlQuote(value: String): String = "\"" + value + "\""

    private fun readClasspathResource(resource: String, maximumBytes: Int): ByteArray {
        val stream = javaClass.getResourceAsStream(resource)
            ?: throw IOException("Packaged HEV runtime resource is missing: " + resource)
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maximumBytes) {
                    throw IOException("Packaged HEV runtime resource exceeds its size limit: " + resource)
                }
                output.write(buffer, 0, count)
            }
            if (total == 0) throw IOException("Packaged HEV runtime resource is empty: " + resource)
            return output.toByteArray()
        }
    }

    private fun verifySha256(bytes: ByteArray, expected: String, name: String) {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val actual = buildString(digest.size * 2) {
            digest.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }
        if (actual != expected) throw IOException(name + " SHA-256 did not match the requested pinned identity")
    }

    private fun stopProcess(process: Process, original: Throwable) {
        if (!process.isAlive) return
        process.destroy()
        try {
            if (!process.waitFor(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                if (!process.waitFor(FORCED_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                    original.addSuppressed(IOException("HEV process did not stop after forced termination"))
                }
            }
        } catch (interrupted: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            original.addSuppressed(interrupted)
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { entries: DirectoryStream<Path> ->
                entries.forEach(::deleteTree)
            }
        }
        Files.deleteIfExists(path)
    }

    private fun isIpv4Literal(value: String): Boolean {
        val octets = value.split('.')
        return octets.size == 4 && octets.all { octet ->
            octet.isNotEmpty() &&
                octet.all { it in '0'..'9' } &&
                (octet == "0" || !octet.startsWith('0')) &&
                octet.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isIpv6Literal(value: String): Boolean {
        if (':' !in value || '%' in value || value.any { it !in "0123456789abcdefABCDEF:." }) return false
        return runCatching { InetAddress.getByName(value) is Inet6Address }.getOrDefault(false)
    }

    private inner class WindowsHevProcessHandle(
        private val process: Process,
        private val runtimeDirectory: Path,
    ) : HevProcessHandle {
        private var closed = false
        private var runtimeDeleted = false
        override val onExit: CompletionStage<Int> = process.onExit().thenApply { exited ->
            cleanupRuntimeDirectory()
            exited.exitValue()
        }

        override fun isAlive(): Boolean = process.isAlive

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L) { "Exit wait timeout cannot be negative" }
            return try {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for HEV to exit", interrupted)
            }
        }

        override fun exitCodeOrNull(): Int? =
            if (process.isAlive) null else process.exitValue()

        @Synchronized
        override fun close() {
            if (closed) return
            if (process.isAlive) {
                process.destroy()
                try {
                    if (!process.waitFor(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        if (!process.waitFor(FORCED_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                            throw IOException("HEV process did not stop after forced termination")
                        }
                    }
                } catch (interrupted: InterruptedException) {
                    process.destroyForcibly()
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while stopping HEV", interrupted)
                }
            }
            cleanupRuntimeDirectory()
            closed = true
        }

        @Synchronized
        private fun cleanupRuntimeDirectory() {
            if (runtimeDeleted) return
            deleteTree(runtimeDirectory)
            runtimeDeleted = true
        }
    }

    private companion object {
        private const val SUPPORTED_VERSION = "2.20.0"
        private const val EXPECTED_EXE_SHA256 = "b7baaaa87de590ec169808e5aba1fc40ebbd47baaaa870b5e8dbac52cf71edfc"
        private const val EXPECTED_WINTUN_SHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"
        private const val HEV_RESOURCE = "/native/windows-x86_64/hev-socks5-tunnel.exe"
        private const val WINTUN_RESOURCE = "/native/windows-x86_64/wintun.dll"
        private const val HEV_FILE = "hev-socks5-tunnel.exe"
        private const val WINTUN_FILE = "wintun.dll"
        private const val CONFIG_FILE = "hev.yaml"
        private const val MAX_EXECUTABLE_BYTES = 64 * 1024 * 1024
        private const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
        private const val SHUTDOWN_GRACE_SECONDS = 3L
        private const val FORCED_SHUTDOWN_SECONDS = 3L
        private const val HEX = "0123456789abcdef"
    }
}

class WindowsHevProviderException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
