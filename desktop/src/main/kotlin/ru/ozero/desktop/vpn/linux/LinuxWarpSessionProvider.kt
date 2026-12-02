package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Owns a root-supervised AmneziaWG userspace tunnel through the installed network helper. */
class LinuxWarpSessionProvider {
    @Volatile
    private var pendingCleanupLeaseId: String? = null

    fun takePendingCleanupSession(): AutoCloseable? = pendingCleanupLeaseId?.let { leaseId ->
        pendingCleanupLeaseId = null
        AutoCloseable { stopLease(leaseId) }
    }

    fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>): LinuxWarpSession {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux WARP runtime can run only on Linux."
        }
        require(routePlan.fwmark == REQUIRED_FWMARK) { "Linux WARP requires the reserved socket mark." }
        require(configIni.isNotBlank() && configIni.length <= MAX_CONFIG_CHARS) {
            "The WARP runtime profile exceeds its size limit."
        }
        require(dnsServers.isNotEmpty() && dnsServers.size <= MAX_DNS_SERVERS) {
            "The WARP profile must contain supported DNS servers."
        }

        val leaseId = UUID.randomUUID().toString()
        val process = try {
            ProcessBuilder(PKEXEC, HELPER, "start", leaseId)
                .redirectErrorStream(true)
                .start()
        } catch (failure: IOException) {
            throw IOException("Could not start the Ozero Linux WARP helper.", failure)
        }
        val input = process.outputStream
        val output = java.util.concurrent.CompletableFuture<String>()
        Thread({ readReadyAndDrain(process.inputStream, output) }, "ozero-warp-helper-output-$leaseId")
            .apply {
                isDaemon = true
                start()
            }
        try {
            input.write(serializeRequest(configIni, routePlan, dnsServers).toByteArray(StandardCharsets.UTF_8))
            input.write('\n'.code)
            input.flush()
            val readyLine = output.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (readyLine != READY_LINE) {
                throw IOException(safeHelperError(readyLine))
            }
            if (!process.isAlive) throw IOException("Linux WARP helper exited after startup.")
            return LinuxWarpSession(leaseId, process, input)
        } catch (failure: Throwable) {
            runCatching { input.close() }.onFailure(failure::addSuppressed)
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(TERM_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    if (!process.waitFor(FORCED_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        failure.addSuppressed(IOException("Linux WARP helper did not exit after forced termination."))
                    }
                }
            }
            runCatching { stopLease(leaseId) }.onFailure { cleanupFailure ->
                pendingCleanupLeaseId = leaseId
                failure.addSuppressed(cleanupFailure)
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while starting the Linux WARP runtime.", failure)
            }
            if (failure is IOException) throw failure
            throw IOException("The Linux WARP runtime could not be started.", failure)
        }
    }

    private fun serializeRequest(configIni: String, plan: RoutePlan, dnsServers: List<String>): String =
        JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "warp")
            .put("runtimeCommit", LINUX_SOURCE_COMMIT)
            .put("interfaceName", plan.interfaceName)
            .put("addresses", jsonArray(plan.addresses))
            .put("mtu", plan.mtu)
            .put("fwmark", REQUIRED_FWMARK)
            .put("tunnelRoutes", jsonArray(plan.tunnelRoutes))
            .put("bypassRoutes", jsonArray(plan.bypassRoutes))
            .put("egressOnly", plan.egressOnly)
            .put("dnsServers", jsonArray(dnsServers))
            .put("profile", configIni)
            .toString()

    private fun jsonArray(values: List<String>): org.json.JSONArray =
        org.json.JSONArray().also { array -> values.forEach(array::put) }

    private fun safeHelperError(output: String): String {
        val firstLine = output.lineSequence().firstOrNull()?.take(MAX_ERROR_CHARS).orEmpty()
        return firstLine.takeIf { it.isNotBlank() && it != READY_LINE }
            ?: "The privileged Linux WARP helper failed before the tunnel became ready."
    }

    private fun readReadyAndDrain(input: InputStream, ready: java.util.concurrent.CompletableFuture<String>) {
        try {
            val firstLine = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) throw IOException("Linux WARP helper closed output before readiness.")
                if (byte == '\n'.code) break
                if (firstLine.size() >= MAX_ERROR_CHARS) {
                    throw IOException("Linux WARP helper readiness response exceeded its limit.")
                }
                firstLine.write(byte)
            }
            ready.complete(String(firstLine.toByteArray(), StandardCharsets.UTF_8))
            val buffer = ByteArray(1024)
            while (input.read(buffer) >= 0) { }
        } catch (failure: Throwable) {
            ready.completeExceptionally(failure)
        }
    }

    private fun stopLease(leaseId: String) {
        val cleanup = try {
            ProcessBuilder(PKEXEC, HELPER, "stop", leaseId)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (failure: IOException) {
            throw IOException("Could not clean up the Linux WARP lease.", failure)
        }
        cleanup.outputStream.close()
        if (!cleanup.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            cleanup.destroyForcibly()
            throw IOException("Linux WARP lease cleanup timed out.")
        }
        if (cleanup.exitValue() != 0) throw IOException("Linux WARP lease cleanup failed.")
    }

    class LinuxWarpSession internal constructor(
        val helperLeaseId: String,
        private val process: Process,
        private val input: OutputStream,
    ) : AutoCloseable {
        private val inputClosed = AtomicBoolean()
        private var closed = false
        val onExit: CompletionStage<Int> = process.onExit().thenApply { it.exitValue() }

        fun isAlive(): Boolean = process.isAlive

        @Synchronized
        override fun close() {
            if (closed) return
            closeInput()
            try {
                if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroy()
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        if (!process.waitFor(2, TimeUnit.SECONDS)) {
                            throw IOException("Linux WARP helper did not stop.")
                        }
                    }
                }
            } catch (failure: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while stopping the Linux WARP helper.", failure)
            }
            val exitCode = if (process.isAlive) null else process.exitValue()
            if (exitCode != 0) LinuxWarpSessionProvider().stopLease(helperLeaseId)
            closed = true
        }

        private fun closeInput() {
            if (inputClosed.compareAndSet(false, true)) runCatching { input.close() }
        }
    }

    private companion object {
        const val PKEXEC = "/usr/bin/pkexec"
        const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
        const val PROTOCOL_VERSION = 1
        const val REQUIRED_FWMARK = 438
        const val LINUX_SOURCE_COMMIT = "08fe3d33bbb116be09a6183d02609311b8b0c9e8"
        const val MAX_CONFIG_CHARS = 65_536
        const val MAX_DNS_SERVERS = 8
        const val MAX_OUTPUT_BYTES = 16 * 1024
        const val MAX_ERROR_CHARS = 512
        const val READY_LINE = "READY"
        const val START_TIMEOUT_SECONDS = 120L
        const val STOP_TIMEOUT_SECONDS = 120L
        const val TERM_TIMEOUT_SECONDS = 2L
        const val FORCED_STOP_TIMEOUT_SECONDS = 5L
    }
}
