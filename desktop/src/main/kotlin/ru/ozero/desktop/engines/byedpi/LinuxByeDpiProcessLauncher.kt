package ru.ozero.desktop.engines.byedpi

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.routing.pkexecDidNotRunCommand

/** Launches the root-owned marked CIADPI build through the lease-based Linux helper. */
internal class LinuxByeDpiProcessLauncher : ByeDpiProcessLauncher {
    override fun start(executable: Path, port: Int, arguments: List<String>): ByeDpiManagedProcess {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux ByeDPI launcher can only run on Linux"
        }
        require(port in MIN_PORT..MAX_PORT)
        verifyBundledExecutable(executable)

        val leaseId = UUID.randomUUID().toString()
        val process = try {
            ProcessBuilder(PKEXEC, HELPER, "start-bydpi", leaseId)
                .redirectErrorStream(true)
                .start()
        } catch (failure: IOException) {
            throw IOException("Could not start the Linux ByeDPI privilege helper", failure)
        }

        val control = process.outputStream
        val ready = CompletableFuture<String>()
        val outputThread = Thread(
            { readReadyAndDrain(process.inputStream, ready) },
            "ozero-bydpi-helper-output-$leaseId",
        ).apply {
            isDaemon = true
            start()
        }
        var childPid: Long? = null
        try {
            control.write(serializeRequest(port, arguments).toByteArray(StandardCharsets.UTF_8))
            control.write('\n'.code)
            control.flush()

            val readyLine = ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val match = READY_PATTERN.matchEntire(readyLine)
                ?: throw IOException("Linux ByeDPI helper returned an invalid readiness response")
            val resolvedChildPid = match.groupValues[1].toLongOrNull()
                ?: throw IOException("Linux ByeDPI helper returned an invalid process identity")
            childPid = resolvedChildPid
            if (!process.isAlive || !isProcessAlive(resolvedChildPid)) {
                throw IOException("Linux ByeDPI helper exited after readiness")
            }
            return LinuxManagedByeDpiProcess(leaseId, resolvedChildPid, process, control)
        } catch (failure: Throwable) {
            val cleanupFailure = cleanupFailedStart(leaseId, process, control)
            outputThread.interrupt()
            if (cleanupFailure != null) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                throw ByeDpiLaunchException(
                    "Linux ByeDPI startup failed and its lease cleanup must be retried",
                    failure,
                    LinuxManagedByeDpiProcess(leaseId, childPid ?: 0L, process, control),
                )
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for the Linux ByeDPI helper", failure)
            }
            if (failure is TimeoutException) {
                throw IOException("Linux ByeDPI helper did not become ready in time")
            }
            if (failure is ExecutionException) {
                throw IOException("Linux ByeDPI helper failed before becoming ready", failure.cause ?: failure)
            }
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux ByeDPI process", failure)
        }
    }

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val PKEXEC = "/usr/bin/pkexec"
        private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
        private const val SETPRIV = "/usr/bin/setpriv"
        private const val BYEDPI_RUNTIME = "/usr/libexec/ozero/ciadpi"
        private const val BYEDPI_VERSION = "0.17.3"
        private const val SOURCE_COMMIT = "7efde1b1296eaaa187b70e951894dde17527489c"
        private const val PATCH_SHA256 = "1a9c8e1ca332c086e0e6ac84c956881678611f96f66fff53430f6bcabb7e6ef7"
        private const val SOCKET_MARK = 438
        private const val MIN_PORT = 1024
        private const val MAX_PORT = 65535
        private const val MAX_READY_LINE_BYTES = 64
        private const val OUTPUT_DRAIN_BUFFER_SIZE = 1024
        private const val READY_TIMEOUT_SECONDS = 60L
        private const val GRACEFUL_STOP_SECONDS = 20L
        private const val TERM_STOP_SECONDS = 2L
        private const val FORCED_STOP_WAIT_SECONDS = 2L
        private const val STOP_CLEANUP_SECONDS = 60L
        private val READY_PATTERN = Regex("READY ([1-9][0-9]{0,18})")

        fun isAvailable(): Boolean = listOf(
            Path.of(PKEXEC),
            Path.of(HELPER),
            Path.of(SETPRIV),
            Path.of(BYEDPI_RUNTIME),
        ).all(::isTrustedExecutable)

        internal fun isProcessAlive(pid: Long): Boolean = try {
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } catch (_: Exception) {
            false
        }

        private fun isTrustedExecutable(path: Path): Boolean {
            return try {
                if (Files.isSymbolicLink(path) ||
                    !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                    !Files.isExecutable(path)
                ) {
                    false
                } else {
                    val uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as? Number
                        ?: return false
                    val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                    uid.toInt() == 0 &&
                        PosixFilePermission.GROUP_WRITE !in permissions &&
                        PosixFilePermission.OTHERS_WRITE !in permissions
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun verifyBundledExecutable(executable: Path) {
            require(Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(executable)) {
                "Bundled ByeDPI executable is unavailable"
            }
            val bundledDigest = sha256(executable)
            val installedDigest = sha256(Path.of(BYEDPI_RUNTIME))
            require(bundledDigest == installedDigest) {
                "Installed ByeDPI runtime does not match the bundled build"
            }
        }

        private fun sha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun serializeRequest(port: Int, arguments: List<String>): String = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "byedpi")
            .put("runtimeVersion", BYEDPI_VERSION)
            .put("sourceCommit", SOURCE_COMMIT)
            .put("patchSha256", PATCH_SHA256)
            .put("socketMark", SOCKET_MARK)
            .put("listenPort", port)
            .put("arguments", JSONArray(arguments))
            .toString()

        private fun readReadyAndDrain(input: InputStream, ready: CompletableFuture<String>) {
            try {
                ready.complete(readBoundedLine(input))
                val buffer = ByteArray(OUTPUT_DRAIN_BUFFER_SIZE)
                while (input.read(buffer) >= 0) {
                }
            } catch (failure: Throwable) {
                ready.completeExceptionally(failure)
            }
        }

        private fun readBoundedLine(input: InputStream): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) throw IOException("Linux ByeDPI helper closed before readiness")
                if (value == '\n'.code) return String(bytes.toByteArray(), StandardCharsets.UTF_8)
                if (bytes.size() >= MAX_READY_LINE_BYTES) {
                    throw IOException("Linux ByeDPI readiness response exceeded the size limit")
                }
                bytes.write(value)
            }
        }

        private fun cleanupFailedStart(leaseId: String, process: Process, control: OutputStream): IOException? {
            runCatching { control.close() }
            try {
                if (!process.waitFor(GRACEFUL_STOP_SECONDS, TimeUnit.SECONDS)) {
                    process.destroy()
                    if (!process.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        if (!process.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                            runCatching { stopLease(leaseId) }
                            return IOException("Linux ByeDPI helper did not stop after startup failure")
                        }
                    }
                }
            } catch (interrupted: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                return IOException("Interrupted while cleaning up a failed Linux ByeDPI start", interrupted)
            }
            if (!process.isAlive &&
                (process.exitValue() == 0 || pkexecDidNotRunCommand(process.exitValue()))
            ) {
                return null
            }
            return try {
                stopLease(leaseId)
                null
            } catch (failure: Exception) {
                if (failure is IOException) {
                    failure
                } else {
                    IOException("Could not clean up the failed Linux ByeDPI lease", failure)
                }
            }
        }

        internal fun stopLease(leaseId: String) {
            val cleanup = ProcessBuilder(PKEXEC, HELPER, "stop", leaseId)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            cleanup.outputStream.close()
            if (!cleanup.waitFor(STOP_CLEANUP_SECONDS, TimeUnit.SECONDS)) {
                cleanup.destroy()
                if (!cleanup.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                    cleanup.destroyForcibly()
                    if (!cleanup.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw IOException("Linux ByeDPI lease cleanup did not stop")
                    }
                }
                throw IOException("Linux ByeDPI lease cleanup timed out")
            }
            if (cleanup.exitValue() != 0) throw IOException("Linux ByeDPI lease cleanup failed")
        }
    }
}

private class LinuxManagedByeDpiProcess(
    private val leaseId: String,
    override val pid: Long,
    private val helper: Process,
    private val control: OutputStream,
) : ByeDpiManagedProcess {
    private val closed = AtomicBoolean(false)
    private val inputClosed = AtomicBoolean(false)
    override val exitSignal: CompletableFuture<Int> = helper.onExit().thenApply { it.exitValue() }

    override fun isAlive(): Boolean = helper.isAlive && LinuxByeDpiProcessLauncher.isProcessAlive(pid)

    override fun drainOutputWithoutLogging() = Unit

    @Synchronized
    override fun terminate(timeoutMillis: Long): Boolean {
        if (closed.get()) return !helper.isAlive
        val helperAliveAtClose = helper.isAlive
        closeInput()
        try {
            val gracefulWait = maxOf(timeoutMillis, GRACEFUL_STOP_SECONDS * 1000)
            if (!helper.waitFor(gracefulWait, TimeUnit.MILLISECONDS)) {
                helper.destroy()
                if (!helper.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                    helper.destroyForcibly()
                    if (!helper.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) return false
                }
            }
        } catch (interrupted: InterruptedException) {
            helper.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while stopping the Linux ByeDPI helper", interrupted)
        }

        val exitCode = if (helper.isAlive) null else helper.exitValue()
        if (helperAliveAtClose && (exitCode == 0 || exitCode?.let(::pkexecDidNotRunCommand) == true)) {
            closed.set(true)
            return true
        }
        if (!helperAliveAtClose || exitCode != 0 || helper.isAlive) {
            LinuxByeDpiProcessLauncher.stopLease(leaseId)
        }
        closed.set(true)
        return !helper.isAlive
    }

    private fun closeInput() {
        if (inputClosed.compareAndSet(false, true)) runCatching { control.close() }
    }

    private companion object {
        const val GRACEFUL_STOP_SECONDS = 20L
        const val TERM_STOP_SECONDS = 2L
        const val FORCED_STOP_WAIT_SECONDS = 2L
    }
}
