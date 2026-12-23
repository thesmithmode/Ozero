package ru.ozero.desktop.vpn.windows

import org.json.JSONObject
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.tgwss.TelegramUnderlaySocketFactory
import ru.ozero.desktop.vpn.core.withCleanupFailure
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Base64
import java.util.Comparator
import java.util.EnumSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

class WindowsTelegramUnderlayRelay internal constructor(
    private val currentUnderlayInterfaceIndex: () -> Int,
    private val installFlowPermit: (WindowsEgressGuard.UnderlayFlow) -> AutoCloseable,
    private val isWindowsHost: () -> Boolean = {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    },
    private val openResource: (String) -> InputStream? = WindowsTelegramUnderlayRelay::class.java::getResourceAsStream,
    private val prepareDirectory: (Path) -> Unit = { directory ->
        val permissions = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        runCatching { Files.setPosixFilePermissions(directory, permissions) }
    },
    private val startHelper: (Path) -> Process = { runtime ->
        ProcessBuilder(runtime.toAbsolutePath().toString(), "run").redirectErrorStream(false).start()
    },
) {
    constructor() : this(WindowsEgressGuard::underlayInterfaceIndex, WindowsEgressGuard::permitUnderlayFlow)

    fun start(): Session {
        require(isWindowsHost()) {
            "TGWSS underlay relay is available on Windows only"
        }
        val interfaceIndex = currentUnderlayInterfaceIndex()
        val runtime = extractRuntime()
        val process = try {
            startHelper(runtime)
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(runtime) }.onFailure(failure::addSuppressed)
            runCatching { runtime.parent?.let(::deleteTree) }.onFailure(failure::addSuppressed)
            throw IOException("Could not start the Windows TGWSS underlay helper", failure)
        }
        return Session(
            process,
            runtime.parent!!,
            interfaceIndex,
            installFlowPermit = installFlowPermit,
        ).also { session ->
            try {
                session.initialize()
            } catch (failure: Throwable) {
                runCatching { session.close() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun extractRuntime(): Path {
        val manifest = readResource(MANIFEST_RESOURCE, MAX_MANIFEST_BYTES)
        val metadata = try {
            JSONObject(String(manifest, StandardCharsets.UTF_8))
        } catch (failure: Throwable) {
            throw IOException("The Windows TGWSS runtime manifest is invalid", failure)
        }
        require(metadata.optInt("version", -1) == 1) { "Unsupported Windows TGWSS helper manifest version" }
        require(metadata.optString("sourceSha256") == EXPECTED_SOURCE_SHA256) {
            "The Windows TGWSS helper source identity is not pinned"
        }
        val expectedBinarySha256 = metadata.optString("binarySha256")
        require(expectedBinarySha256.matches(SHA256_PATTERN)) { "Windows TGWSS helper digest is invalid" }
        val bytes = readResource(HELPER_RESOURCE, MAX_EXECUTABLE_BYTES)
        require(sha256(bytes) == expectedBinarySha256) { "Windows TGWSS helper SHA-256 verification failed" }
        val directory = Files.createTempDirectory("ozero-tgwss-windows-")
        return try {
            prepareDirectory(directory)
            val helper = directory.resolve(HELPER_FILE)
            Files.write(helper, bytes)
            helper
        } catch (failure: Throwable) {
            runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
            throw IOException("Could not prepare the Windows TGWSS helper", failure)
        }
    }

    private fun readResource(name: String, maximumBytes: Int): ByteArray {
        val input = openResource(name)
            ?: throw IOException("A required Windows TGWSS helper resource is missing")
        return input.use { stream ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > maximumBytes) throw IOException("A Windows TGWSS helper resource exceeds its size limit")
                output.write(buffer, 0, count)
            }
            if (total == 0) throw IOException("A required Windows TGWSS helper resource is empty")
            output.toByteArray()
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    private class OwnedRuntimeRemoval : (Path) -> Unit {
        private var helperRemoved = false

        override fun invoke(root: Path) {
            val attributes = try {
                Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return
            }
            if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther) {
                throw IOException("Windows TGWSS runtime directory was replaced")
            }
            if (!helperRemoved) {
                Files.deleteIfExists(root.resolve(HELPER_FILE))
                helperRemoved = true
            }
            // Unknown children are not owned: report a nonempty directory instead of sweeping it.
            Files.deleteIfExists(root)
        }
    }

    class Session internal constructor(
        private val helper: Process,
        private val runtimeDirectory: Path,
        private val interfaceIndex: Int,
        private val openSocket: () -> Socket = { Socket() },
        private val removeRuntime: (Path) -> Unit = OwnedRuntimeRemoval(),
        private val installFlowPermit: (WindowsEgressGuard.UnderlayFlow) -> AutoCloseable,
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        private val outputLock = Any()
        private val leasesLock = Any()
        private val leasesById = mutableMapOf<Long, LeaseEntry>()
        private val leasesByTuple = mutableMapOf<FlowKey, LeaseEntry>()
        private val ready = CompletableFuture<Ready>()
        private val readerDone = CompletableFuture<Unit>()
        private val readerFailure = AtomicReference<Throwable?>()
        init {
            Thread(::readOutput, "ozero-tgwss-windows-control").apply {
                isDaemon = true
                start()
            }
            Thread(::drainError, "ozero-tgwss-windows-helper-stderr").apply {
                isDaemon = true
                start()
            }
        }
        private var token = ByteArray(0)
        private var port = 0

        fun initialize() {
            val request = JSONObject().put("version", 1).put("interfaceIndex", interfaceIndex)
            synchronized(outputLock) {
                helper.outputStream.write(request.toString().toByteArray(StandardCharsets.US_ASCII))
                helper.outputStream.write('\n'.code)
                helper.outputStream.flush()
            }
            val result = try {
                ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (failure: TimeoutException) {
                throw IOException("Windows TGWSS helper did not become ready", failure)
            }
            check(helper.isAlive) { "Windows TGWSS helper exited after readiness" }
            port = result.port
            token = result.token
        }

        fun socketFactory(): SocketFactory = TelegramUnderlaySocketFactory(::connectTelegram)

        internal fun connectTelegram(destination: InetSocketAddress, timeoutMillis: Int): Socket {
            val remote = requireTelegramTarget(destination)
            check(!closed.get()) { "Windows TGWSS underlay relay is closed" }
            val socket = openSocket()
            var flowKey: FlowKey? = null
            try {
                socket.connect(
                    InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port),
                    timeoutMillis.takeIf { it > 0 }?.coerceAtMost(CONNECT_TIMEOUT_MILLIS)
                        ?: CONNECT_TIMEOUT_MILLIS,
                )
                socket.soTimeout = CONNECT_TIMEOUT_MILLIS
                flowKey = authenticateAndConnect(socket, remote, destination.port)
                synchronized(leasesLock) {
                    if (flowKey !in leasesByTuple) {
                        throw IOException("Windows TGWSS helper connected without an active exact WFP flow lease")
                    }
                }
                socket.soTimeout = 0
                return LeasedRelaySocket(socket) { releaseFlow(flowKey!!) }
            } catch (failure: Throwable) {
                runCatching { socket.close() }.onFailure(failure::addSuppressed)
                flowKey?.let { runCatching { releaseFlow(it) }.onFailure(failure::addSuppressed) }
                if (failure is IOException) throw failure
                throw IOException("Could not establish a Windows Telegram WSS underlay connection", failure)
            } finally {
                if (closed.get()) runCatching { socket.close() }
            }
        }

        private fun requireTelegramTarget(destination: InetSocketAddress): Inet4Address {
            val remote = destination.address
                ?: throw IOException("Windows TGWSS underlay requires a resolved destination")
            val remoteIp = remote.hostAddress
            if (remote !is Inet4Address ||
                destination.port != WSS_PORT ||
                TelegramDestination.resolve(remoteIp, destination.port) == null
            ) {
                throw IOException("Windows TGWSS underlay destination is not an allowed Telegram IPv4 endpoint")
            }
            return remote
        }

        private fun authenticateAndConnect(socket: Socket, remote: Inet4Address, remotePort: Int): FlowKey {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            writeAll(output, byteArrayOf(5, 1, 2))
            if (!readExact(input, 2).contentEquals(byteArrayOf(5, 2))) {
                throw IOException("Windows TGWSS helper did not require credential authentication")
            }
            val user = SOCKS_USERNAME.toByteArray(StandardCharsets.US_ASCII)
            writeAll(output, byteArrayOf(1, user.size.toByte()))
            writeAll(output, user)
            writeAll(output, byteArrayOf(token.size.toByte()))
            writeAll(output, token)
            if (!readExact(input, 2).contentEquals(byteArrayOf(1, 0))) {
                throw IOException("Windows TGWSS helper rejected its session credential")
            }
            val address = remote.address
            writeAll(
                output,
                byteArrayOf(5, 1, 0, 1) + address + byteArrayOf(
                    (remotePort ushr 8).toByte(),
                    remotePort.toByte(),
                ),
            )
            val reply = readExact(input, 4)
            if (!reply.contentEquals(byteArrayOf(5, 0, 0, 1))) {
                throw IOException("Windows TGWSS helper could not connect through the physical underlay")
            }
            val boundAddress = InetAddress.getByAddress(readExact(input, 4)).hostAddress
            val boundPortBytes = readExact(input, 2)
            val boundPort = ((boundPortBytes[0].toInt() and 0xFF) shl 8) or
                (boundPortBytes[1].toInt() and 0xFF)
            return FlowKey(interfaceIndex, boundAddress, boundPort, remote.hostAddress, remotePort)
        }

        private fun readOutput() {
            try {
                BufferedReader(InputStreamReader(helper.inputStream, StandardCharsets.US_ASCII)).use { reader ->
                    val firstLine =
                        reader.readLine() ?: throw IOException("Windows TGWSS helper closed before readiness")
                    ready.complete(parseReady(firstLine))
                    while (true) {
                        val line = reader.readLine() ?: break
                        handleEvent(line)
                    }
                }
                if (!ready.isDone) {
                    ready.completeExceptionally(IOException("Windows TGWSS helper closed before readiness"))
                }
            } catch (failure: Throwable) {
                ready.completeExceptionally(failure)
                helper.destroyForcibly()
                runCatching { helper.waitFor(FORCE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                runCatching { closeAllLeases() }.onFailure { readerFailure.compareAndSet(null, it) }
                readerDone.complete(Unit)
            }
        }

        private fun handleEvent(line: String) {
            val parts = line.split(' ')
            when {
                parts.size == 7 && parts[0] == "FLOW" -> handleFlow(parts)
                parts.size == 2 && parts[0] == "CLOSED" -> parts[1].toLongOrNull()?.let(::releaseFlowById)
                else -> throw IOException("Windows TGWSS helper returned an invalid control event")
            }
        }

        private fun handleFlow(parts: List<String>) {
            val id = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return deny(parts[1])
            val flow = admissibleFlow(parts) ?: return deny(id.toString())
            val key = with(flow) { FlowKey(interfaceIndex, localAddress, localPort, remoteAddress, remotePort) }
            val permit = try {
                installFlowPermit(flow)
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught(
                    "Telegram WSS",
                    "Install Windows relay flow permit",
                    failure,
                )
                deny(id.toString())
                return
            }
            val entry = LeaseEntry(id, key, permit)
            val duplicate = synchronized(leasesLock) {
                if (closed.get() || key in leasesByTuple || id in leasesById) {
                    true
                } else {
                    leasesById[id] = entry
                    leasesByTuple[key] = entry
                    false
                }
            }
            if (duplicate) {
                permit.close()
                deny(id.toString())
                return
            }
            try {
                sendCommand("ALLOW $id")
            } catch (failure: Throwable) {
                runCatching { releaseFlowById(id) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        /** Parses a FLOW event and returns it only when it is an IPv4 Telegram WSS flow on the relay interface. */
        private fun admissibleFlow(parts: List<String>): WindowsEgressGuard.UnderlayFlow? {
            val flowInterface = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val localPort = parts[4].toIntOrNull() ?: return null
            val remotePort = parts[6].toIntOrNull() ?: return null
            val localAddress = runCatching { RouteInputs.ip(parts[3]) }.getOrNull()
            if (flowInterface != interfaceIndex || localPort !in 1..65_535 || remotePort != WSS_PORT) return null
            if (localAddress == null || localAddress.literal != parts[3] || localAddress.family != 4) return null
            if (TelegramDestination.resolve(parts[5], remotePort) == null) return null
            return try {
                WindowsEgressGuard.UnderlayFlow(
                    interfaceIndex = flowInterface,
                    localAddress = parts[3],
                    localPort = localPort,
                    remoteAddress = parts[5],
                    remotePort = remotePort,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun deny(id: String) {
            runCatching { sendCommand("DENY $id") }
        }

        private fun sendCommand(value: String) {
            synchronized(outputLock) {
                if (closed.get()) throw IOException("Windows TGWSS underlay relay is closed")
                helper.outputStream.write(value.toByteArray(StandardCharsets.US_ASCII))
                helper.outputStream.write('\n'.code)
                helper.outputStream.flush()
            }
        }

        private fun releaseFlow(key: FlowKey) {
            val entry = synchronized(leasesLock) { leasesByTuple[key] } ?: return
            releaseEntry(entry)
        }

        private fun releaseFlowById(id: Long) {
            val entry = synchronized(leasesLock) { leasesById[id] } ?: return
            releaseEntry(entry)
        }

        private fun releaseEntry(entry: LeaseEntry) {
            entry.lease.close()
            synchronized(leasesLock) {
                if (leasesById[entry.id] === entry) leasesById.remove(entry.id)
                if (leasesByTuple[entry.key] === entry) leasesByTuple.remove(entry.key)
            }
        }

        private fun closeAllLeases() {
            val active = synchronized(leasesLock) { leasesById.values.toList() }
            var failure: Throwable? = null
            active.forEach { entry ->
                try {
                    releaseEntry(entry)
                } catch (closeFailure: Throwable) {
                    failure = failure.withCleanupFailure(closeFailure)
                }
            }
            failure?.let { throw IOException("Could not release all Windows TGWSS WFP leases", it) }
        }

        private fun drainError() {
            helper.errorStream.use { input ->
                val buffer = ByteArray(1024)
                while (input.read(buffer) >= 0) Unit
            }
        }

        // Accessed only while holding the close monitor.
        private var runtimeRemoved = false
        private var retryShutdown = false

        private fun finishRuntimeRemoval() {
            if (runtimeRemoved) return
            removeRuntime(runtimeDirectory)
            runtimeRemoved = true
        }

        @Synchronized
        override fun close() {
            if (!closed.compareAndSet(false, true) && !retryShutdown) {
                finishRuntimeRemoval()
                return
            }
            var failure: Throwable? = null
            try {
                stopHelper(helper, outputLock)
            } catch (closeFailure: Throwable) {
                failure = closeFailure
                runCatching { helper.destroyForcibly() }.onFailure { failure = failure.withCleanupFailure(it) }
            } finally {
                runCatching { readerDone.get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    .onFailure { failure = failure.withCleanupFailure(it) }
                runCatching { closeAllLeases() }
                    .onFailure { failure = failure.withCleanupFailure(it) }
                readerFailure.get()?.let { failure = failure.withCleanupFailure(it) }
                token.fill(0)
                runCatching { if (!helper.isAlive) finishRuntimeRemoval() }
                    .onFailure { failure = failure.withCleanupFailure(it) }
            }
            val exitCode = if (helper.isAlive) null else helper.exitValue()
            if (exitCode != null && exitCode != 0) {
                val exitFailure = IOException("Windows TGWSS underlay helper exited with status $exitCode")
                failure = failure.withCleanupFailure(exitFailure)
            }
            // Keep denying new work from the first close onward; retry ownership is independent.
            retryShutdown = helper.isAlive || synchronized(leasesLock) { leasesById.isNotEmpty() }
            failure?.let {
                throw IOException("Could not stop the Windows TGWSS underlay relay cleanly", it)
            }
        }

        private fun parseReady(line: String): Ready {
            val fields = line.split(' ')
            if (fields.size != 3 ||
                fields[0] != "READY"
            ) {
                throw IOException("Windows TGWSS helper returned invalid readiness metadata")
            }
            val readyPort =
                fields[1].toIntOrNull() ?: throw IOException("Windows TGWSS helper returned an invalid port")
            if (readyPort !in 1..MAX_PORT) throw IOException("Windows TGWSS helper returned an invalid port")
            val secret = try {
                Base64.getUrlDecoder().decode(fields[2])
            } catch (failure: IllegalArgumentException) {
                throw IOException("Windows TGWSS helper returned an invalid credential", failure)
            }
            if (secret.size != TOKEN_BYTES) {
                secret.fill(0)
                throw IOException("Windows TGWSS helper returned an invalid credential")
            }
            return Ready(readyPort, secret)
        }

        private data class Ready(val port: Int, val token: ByteArray)
        private data class LeaseEntry(val id: Long, val key: FlowKey, val lease: AutoCloseable)
        private data class FlowKey(
            val interfaceIndex: Int,
            val localAddress: String,
            val localPort: Int,
            val remoteAddress: String,
            val remotePort: Int,
        )
    }

    private class LeasedRelaySocket(
        private val delegate: Socket,
        private val release: () -> Unit,
    ) : Socket() {
        private val closed = AtomicBoolean(false)

        override fun getInputStream() = delegate.getInputStream()
        override fun getOutputStream() = delegate.getOutputStream()
        override fun isConnected() = delegate.isConnected
        override fun isBound() = delegate.isBound
        override fun isClosed() = closed.get() || delegate.isClosed
        override fun isInputShutdown() = delegate.isInputShutdown
        override fun isOutputShutdown() = delegate.isOutputShutdown
        override fun getInetAddress() = delegate.inetAddress
        override fun getPort() = delegate.port
        override fun getLocalAddress() = delegate.localAddress
        override fun getLocalPort() = delegate.localPort
        override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress
        override fun getSoTimeout() = delegate.soTimeout
        override fun setSoTimeout(timeout: Int) = delegate.setSoTimeout(timeout)
        override fun getTcpNoDelay() = delegate.tcpNoDelay
        override fun setTcpNoDelay(on: Boolean) = delegate.setTcpNoDelay(on)
        override fun getKeepAlive() = delegate.keepAlive
        override fun setKeepAlive(on: Boolean) = delegate.setKeepAlive(on)
        override fun getChannel(): java.nio.channels.SocketChannel? = delegate.channel
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            throw SocketException("Windows TGWSS relay sockets are already connected")
        }

        override fun bind(endpoint: SocketAddress?) {
            throw SocketException("Windows TGWSS relay sockets do not support caller-selected local bindings")
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var failure: Throwable? = null
            try {
                delegate.close()
            } catch (closeFailure: Throwable) {
                failure = closeFailure
            }
            try {
                release()
            } catch (releaseFailure: Throwable) {
                if (failure == null) failure = releaseFailure else failure.addSuppressed(releaseFailure)
            }
            failure?.let { throw IOException("Could not close the Windows TGWSS socket and its WFP lease", it) }
        }
    }

    private companion object {
        const val HELPER_RESOURCE = "/native/tgwss-underlay/windows-x86_64/ozero-tgwss-underlay.exe"
        const val MANIFEST_RESOURCE = "/native/tgwss-underlay/windows-x86_64/source-manifest.json"
        const val HELPER_FILE = "ozero-tgwss-underlay.exe"
        const val EXPECTED_SOURCE_SHA256 = "9b63c60090d424cb79672831f51169f9275e09f4627565305baef6959cdf32c6"
        val SHA256_PATTERN = Regex("[0-9a-f]{64}")
        const val MAX_EXECUTABLE_BYTES = 64 * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 16 * 1024
        const val READY_TIMEOUT_SECONDS = 10L
        const val STOP_TIMEOUT_SECONDS = 5L
        const val FORCE_STOP_TIMEOUT_SECONDS = 2L
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val MAX_PORT = 65_535
        const val TOKEN_BYTES = 32
        const val WSS_PORT = 443
        const val SOCKS_USERNAME = "ozero-tgwss"

        fun stopHelper(helper: Process, outputLock: Any) {
            synchronized(outputLock) { helper.outputStream.close() }
            if (helper.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return
            helper.destroy()
            if (helper.waitFor(FORCE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return
            helper.destroyForcibly()
            if (!helper.waitFor(FORCE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw IOException("Windows TGWSS underlay helper did not exit after forced termination")
            }
        }
    }
}

private fun readExact(input: InputStream, size: Int): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val count = input.read(bytes, offset, size - offset)
        if (count < 0) throw IOException("Windows TGWSS helper closed during SOCKS negotiation")
        offset += count
    }
    return bytes
}

private fun writeAll(output: OutputStream, bytes: ByteArray) {
    output.write(bytes)
    output.flush()
}
