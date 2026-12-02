package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class LinuxHevPrivilegedProvider : HevPrivilegedProvider {
    override fun start(request: HevPrivilegedStartRequest): HevProcessHandle {
        validateRequest(request)
        val leaseId = UUID.randomUUID().toString()
        val process = try {
            ProcessBuilder(PKEXEC, HELPER, "start", leaseId).start()
        } catch (failure: IOException) {
            throw IOException("Could not start the Ozero Linux privilege helper", failure)
        }

        val input = process.outputStream
        var outputThread: Thread? = null
        var errorThread: Thread? = null
        try {
            val ready = CompletableFuture<String>()
            outputThread = Thread(
                { readReadyAndDrain(process.inputStream, ready) },
                "ozero-hev-helper-output-" + leaseId,
            ).apply {
                isDaemon = true
                start()
            }
            errorThread = Thread(
                { drainWithoutLogging(process.errorStream) },
                "ozero-hev-helper-error-" + leaseId,
            ).apply {
                isDaemon = true
                start()
            }

            input.write(serializeRequest(request).toByteArray(StandardCharsets.UTF_8))
            input.write(10)
            input.flush()

            val readyLine = ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (readyLine != READY_LINE) {
                throw IOException("Ozero Linux privilege helper returned an invalid readiness response")
            }
            if (!process.isAlive) {
                throw IOException("Ozero Linux privilege helper exited after readiness")
            }
            return LinuxHevProcessHandle(leaseId, process, input)
        } catch (failure: Throwable) {
            stopAfterFailedStart(process, input)?.let(failure::addSuppressed)
            outputThread?.interrupt()
            errorThread?.interrupt()
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for the Linux privilege helper", failure)
            }
            if (failure is TimeoutException) {
                throw IOException("Linux privilege helper did not become ready in time")
            }
            if (failure is ExecutionException) {
                throw IOException("Linux privilege helper failed before becoming ready", failure.cause ?: failure)
            }
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux HEV tunnel", failure)
        }
    }

    private fun validateRequest(request: HevPrivilegedStartRequest) {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux HEV privileged provider can only run on Linux"
        }
        require(request.runtime.platform == HevRuntimePlatform.LINUX_X86_64)
        require(request.runtime.version == HEV_VERSION)
        require(request.runtime.executableSha256 == HEV_SHA256)
        require(request.runtime.wintunDllSha256 == null)
        require(request.proxyEndpoint.port in MIN_SOCKS_PORT..65_535)
        require(request.proxyEndpoint.host == "::1" || isLoopbackIpv4(request.proxyEndpoint.host)) {
            "Proxy endpoint must be a numeric loopback address"
        }
        require(isValidTunnelIpv4(request.tunnel.ipv4Address))
        require(request.tunnel.ipv6Address == null || isValidTunnelIpv6(request.tunnel.ipv6Address))
        require(request.socketMark == REQUIRED_FWMARK)
    }

    private fun serializeRequest(request: HevPrivilegedStartRequest): String =
        JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "hev")
            .put("runtimeVersion", request.runtime.version)
            .put("runtimePlatform", request.runtime.platform.name)
            .put("runtimeSha256", request.runtime.executableSha256)
            .put("socksHost", request.proxyEndpoint.host)
            .put("socksPort", request.proxyEndpoint.port)
            .put("interfaceName", request.tunnel.interfaceName)
            .put("ipv4Address", request.tunnel.ipv4Address)
            .put("ipv6Address", request.tunnel.ipv6Address ?: JSONObject.NULL)
            .put("mtu", request.tunnel.mtu)
            .put("udpMode", request.tunnel.udpMode.yamlValue)
            .put("fwmark", request.socketMark)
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

    private fun drainWithoutLogging(input: InputStream) {
        val buffer = ByteArray(OUTPUT_DRAIN_BUFFER_SIZE)
        try {
            while (input.read(buffer) >= 0) {
            }
        } catch (_: IOException) {
        }
    }

    private fun readBoundedLine(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) throw EOFException("Helper closed its output before READY")
            if (value == 10) return String(bytes.toByteArray(), StandardCharsets.UTF_8)
            if (bytes.size() >= MAX_READY_LINE_BYTES) {
                throw IOException("Helper readiness response exceeded the size limit")
            }
            bytes.write(value)
        }
    }

    private fun stopAfterFailedStart(process: Process, input: OutputStream): IOException? {
        runCatching { input.close() }
        if (!process.isAlive) return null
        return try {
            if (process.waitFor(FAILED_START_GRACE_SECONDS, TimeUnit.SECONDS)) {
                null
            } else {
                process.destroy()
                if (process.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                    null
                } else {
                    process.destroyForcibly()
                    if (process.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        null
                    } else {
                        IOException("Linux HEV helper did not stop after forced termination")
                    }
                }
            }
        } catch (failure: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            IOException("Interrupted while cleaning up a failed Linux HEV start", failure)
        }
    }

    private fun isLoopbackIpv4(value: String): Boolean {
        val octets = parseIpv4(value) ?: return false
        return octets[0] == 127
    }

    private fun isValidTunnelIpv4(value: String): Boolean {
        val octets = parseIpv4(value) ?: return false
        return octets.any { it != 0 } && octets[0] != 127 && octets[0] !in 224..239
    }

    private fun parseIpv4(value: String): List<Int>? {
        val octets = value.split('.')
        if (octets.size != 4) return null
        val parsed = ArrayList<Int>(4)
        for (octet in octets) {
            if (!octet.matches(Regex("0|[1-9][0-9]{0,2}"))) return null
            val number = octet.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            parsed.add(number)
        }
        return parsed
    }

    private fun isValidTunnelIpv6(value: String): Boolean {
        if (value.length > 45 ||
            '%' in value ||
            ':' !in value ||
            !value.all { it in "0123456789abcdefABCDEF:." }
        ) {
            return false
        }
        return runCatching {
            val address = InetAddress.getByName(value)
            address is Inet6Address &&
                !address.isAnyLocalAddress &&
                !address.isMulticastAddress &&
                !address.isLoopbackAddress
        }.getOrDefault(false)
    }

    private class LinuxHevProcessHandle(
        private val leaseId: String,
        private val process: Process,
        private val input: OutputStream,
    ) : HevProcessHandle {
        private var closed = false
        private val inputClosed = AtomicBoolean(false)
        private val exitFuture = process.onExit().thenApply { it.exitValue() }

        override val onExit: CompletionStage<Int> get() = exitFuture

        init {
            exitFuture.whenComplete { _, _ -> closeInput() }
        }

        override fun isAlive(): Boolean = process.isAlive

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L)
            return process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        }

        override fun exitCodeOrNull(): Int? = if (process.isAlive) null else process.exitValue()

        @Synchronized
        override fun close() {
            if (closed) return
            val aliveAtClose = process.isAlive
            closeInput()

            try {
                if (!process.waitFor(GRACEFUL_STOP_SECONDS, TimeUnit.SECONDS)) {
                    process.destroy()
                    if (!process.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        if (!process.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                            throw IOException("Linux HEV helper did not stop after forced termination")
                        }
                    }
                }
            } catch (failure: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while stopping the Linux HEV helper", failure)
            }

            val exitCode = if (process.isAlive) null else process.exitValue()
            if (!aliveAtClose || exitCode != 0 || process.isAlive) {
                stopExitedLease(leaseId)
            }
            closed = true
        }

        private fun closeInput() {
            if (inputClosed.compareAndSet(false, true)) {
                runCatching { input?.close() }
            }
        }

        companion object {
            private const val GRACEFUL_STOP_SECONDS = 20L
            private const val TERM_STOP_SECONDS = 2L
            private const val FORCED_STOP_WAIT_SECONDS = 2L

            private fun stopExitedLease(leaseId: String) {
                val cleanup = try {
                    ProcessBuilder(
                        LinuxHevPrivilegedProvider.PKEXEC,
                        LinuxHevPrivilegedProvider.HELPER,
                        "stop",
                        leaseId,
                    )
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (failure: IOException) {
                    throw IOException("Could not clean up the stopped Linux HEV lease", failure)
                }
                cleanup.outputStream.close()
                try {
                    if (!cleanup.waitFor(STOP_CLEANUP_SECONDS, TimeUnit.SECONDS)) {
                        cleanup.destroy()
                        if (!cleanup.waitFor(TERM_STOP_SECONDS, TimeUnit.SECONDS)) {
                            cleanup.destroyForcibly()
                            if (!cleanup.waitFor(FORCED_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                                throw IOException("Linux HEV lease cleanup did not stop")
                            }
                        }
                        throw IOException("Linux HEV lease cleanup timed out")
                    }
                } catch (failure: InterruptedException) {
                    cleanup.destroyForcibly()
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while cleaning up the Linux HEV lease", failure)
                }
                if (cleanup.exitValue() != 0) {
                    throw IOException("Linux HEV lease cleanup failed with status ${cleanup.exitValue()}")
                }
            }

            private const val STOP_CLEANUP_SECONDS = 60L
        }
    }

    companion object {
        private const val PKEXEC = "/usr/bin/pkexec"
        private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
        private const val PROTOCOL_VERSION = 1
        private const val READY_LINE = "READY"
        private const val READY_TIMEOUT_SECONDS = 60L
        private const val MAX_READY_LINE_BYTES = 64
        private const val OUTPUT_DRAIN_BUFFER_SIZE = 1024
        private const val FAILED_START_GRACE_SECONDS = 20L
        private const val TERM_STOP_SECONDS = 2L
        private const val FORCED_STOP_WAIT_SECONDS = 2L
        private const val REQUIRED_FWMARK = 438
        private const val MIN_SOCKS_PORT = 1024
        private const val HEV_VERSION = "2.20.0"
        private const val HEV_SHA256 = "e41895a668b2c1d3f80d3e84ea4f1280cd2c54dd8adfadc59d29351d1a76c528"
    }
}
