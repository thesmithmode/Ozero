package ru.ozero.desktop.vpn.linux

import java.io.EOFException
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.settings.startSelfParentBoundLinuxProcess
import ru.ozero.desktop.settings.stopCancelledLaunch

internal object LinuxEmbeddedAuthLauncher {
    private val timer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ozero-auth-timeout").apply { isDaemon = true }
    }

    fun launch(command: List<String>, configure: (ProcessBuilder) -> Unit): Process =
        launchWith(command, configure)

    internal fun launchWith(
        command: List<String>,
        configure: (ProcessBuilder) -> Unit,
        openServer: (Path) -> ServerSocketChannel = { ServerSocketChannel.open(StandardProtocolFamily.UNIX) },
        startProcess: (ProcessBuilder) -> Process = ::startSelfParentBoundLinuxProcess,
        deletePath: (Path) -> Unit = { Files.deleteIfExists(it) },
    ): Process {
        val directory = Files.createTempDirectory(
            Path.of("/tmp"),
            "ozero-auth-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
        )
        val path = directory.resolve("s")
        var server: ServerSocketChannel? = null
        try {
            val boundServer = openServer(path)
            server = boundServer
            boundServer.bind(UnixDomainSocketAddress.of(path))
            val random = ByteArray(32).also(SecureRandom()::nextBytes)
            val secret = random.joinToString("") { "%02x".format(it.toInt() and 255) }
            random.fill(0)
            val builder = ProcessBuilder(command)
            configure(builder)
            builder.environment()["OZERO_EMBEDDED_AUTH"] = "1"
            val process = startProcess(builder)
            try {
                val setup = "$path $secret\n".toByteArray(StandardCharsets.US_ASCII)
                try {
                    process.outputStream.write(setup)
                    process.outputStream.flush()
                } finally {
                    setup.fill(0)
                }
                Thread({ serve(boundServer, path, directory, secret, process) }, "ozero-auth-channel").apply {
                    isDaemon = true
                    start()
                }
                return process
            } catch (failure: Throwable) {
                suppressCleanupFailure(failure) { stopCancelledLaunch(process) }
                throw failure
            }
        } catch (failure: Throwable) {
            suppressCleanupFailure(failure) { server?.close() }
            suppressCleanupFailure(failure) { deletePath(path) }
            suppressCleanupFailure(failure) { deletePath(directory) }
            throw failure
        }
    }

    private inline fun suppressCleanupFailure(primary: Throwable, cleanup: () -> Unit) {
        try {
            cleanup()
        } catch (failure: Throwable) {
            if (failure !== primary) primary.addSuppressed(failure)
        }
    }

    private fun serve(server: ServerSocketChannel, path: Path, directory: Path, secret: String, process: Process) {
        var channel: SocketChannel? = null
        var active: LinuxAuthPrompt? = null
        val accepted = AtomicReference<SocketChannel?>()
        val expired = AtomicBoolean(false)
        val deadline = timer.schedule({
            expired.set(true)
            runCatching { server.close() }
            runCatching { accepted.get()?.close() }
            process.destroy()
        }, 120, TimeUnit.SECONDS)
        try {
            process.onExit().thenRun { runCatching { server.close() } }
            val socket = server.accept()
            channel = socket
            accepted.set(socket)
            if (expired.get()) socket.close()
            process.onExit().thenRun { runCatching { socket.close() } }
            Files.deleteIfExists(path)
            Files.deleteIfExists(directory)
            server.close()
            val input = Channels.newInputStream(socket)
            val received = readLine(input, 64)
            if (!MessageDigest.isEqual(
                    received.toByteArray(StandardCharsets.US_ASCII),
                    secret.toByteArray(StandardCharsets.US_ASCII),
                )
            ) {
                throw SecurityException("Invalid authentication channel")
            }
            deadline.cancel(false)
            while (true) {
                val line = readLine(input, 16384)
                if (line == "X") {
                    LinuxAuthPromptBridge.dismiss(active)
                    active = null
                    continue
                }
                val fields = line.split(' ', limit = 6)
                require(fields.size == 6 && fields[0] == "Q" && fields[1] in setOf("0", "1") && active == null)
                fun decode(value: String) = String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)
                val request = LinuxAuthPrompt(
                    decode(fields[2]),
                    fields[1] == "1",
                    decode(fields[3]).ifEmpty { null },
                    decode(fields[4]).ifEmpty { null },
                    decode(fields[5]),
                ) { value ->
                    sendAnswer(socket, process, value)
                }
                active = request
                LinuxAuthPromptBridge.show(request)
            }
        } catch (_: EOFException) {
            // The agent closes its channel before returning pkexec's exit status.
            LinuxAuthPromptBridge.dismiss(active)
            try {
                process.waitFor(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            stopCancelledLaunch(process)
        } catch (_: Exception) {
            stopCancelledLaunch(process)
        } finally {
            deadline.cancel(false)
            LinuxAuthPromptBridge.dismiss(active)
            runCatching { channel?.close() }
            runCatching { server.close() }
            runCatching { Files.deleteIfExists(path) }
            runCatching { Files.deleteIfExists(directory) }
        }
    }

    private fun sendAnswer(socket: SocketChannel, process: Process, value: ByteArray?) {
        val frame = if (value == null || value.isEmpty() || value.size > 4096) {
            "C\n".toByteArray(StandardCharsets.US_ASCII)
        } else {
            val encoded = Base64.getEncoder().encode(value)
            try {
                ByteArray(encoded.size + 3).also {
                    it[0] = 'A'.code.toByte()
                    it[1] = ' '.code.toByte()
                    encoded.copyInto(it, 2)
                    it[it.lastIndex] = '\n'.code.toByte()
                }
            } finally {
                encoded.fill(0)
            }
        }
        Thread({
            try {
                val buffer = ByteBuffer.wrap(frame)
                while (buffer.hasRemaining()) socket.write(buffer)
            } catch (_: Exception) {
                process.destroy()
            } finally {
                frame.fill(0)
            }
        }, "ozero-auth-answer").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLine(input: InputStream, limit: Int): String {
        val bytes = ByteArray(limit + 1)
        var size = 0
        while (true) {
            val value = input.read()
            if (value < 0) throw EOFException()
            if (value == '\n'.code) return String(bytes, 0, size, StandardCharsets.US_ASCII)
            require(size < limit)
            bytes[size++] = value.toByte()
        }
    }
}
