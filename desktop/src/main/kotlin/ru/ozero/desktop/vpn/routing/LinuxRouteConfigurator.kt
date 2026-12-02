package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Delegates privileged TUN and route ownership to the versioned, lease-based root helper.
 * The desktop process never edits routes directly and never invokes a shell.
 */
class LinuxRouteConfigurator : RouteConfigurator {
    fun createSingboxPolicyTunLease(addresses: List<String>, mtu: Int, parentLeaseId: String? = null): AutoCloseable {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux sing-box TUN provisioning can only run on Linux"
        }
        require(addresses == RoutePlan.SINGBOX_TUN_ADDRESSES) {
            "Linux sing-box TUN addresses must match the helper-owned policy interface"
        }
        require(mtu == RoutePlan.SINGBOX_TUN_MTU) {
            "Linux sing-box TUN MTU must match the helper-owned policy interface"
        }
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        val request = buildString {
            append("{\"version\":1,\"mode\":\"singbox-tun\",\"interfaceName\":\"ozero-sbox\",\"addresses\":")
            append(jsonArray(addresses))
            append(",\"mtu\":").append(mtu)
            parentLeaseId?.let { append(",\"parentLeaseId\":\"").append(it).append('"') }
            append('}')
        }
        return activateLinuxRouteLease(
            start = { helper.startSingboxTun(leaseId, request) },
            stop = { helper.stop(leaseId) },
        )
    }

    fun createUrnetworkTunLease(addresses: List<String>, mtu: Int): LinuxHelperLease {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux URnetwork TUN provisioning can only run on Linux"
        }
        require(addresses.isNotEmpty() && addresses.size <= 16)
        require(mtu in 576..9000)
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        val request = buildString {
            append("{\"version\":1,\"mode\":\"urnetwork-tun\",\"interfaceName\":\"ozero-urnet\",\"addresses\":")
            append(jsonArray(addresses))
            append(",\"mtu\":").append(mtu).append('}')
        }
        val lease = activateLinuxRouteLease(
            start = { helper.startUrnetworkTun(leaseId, request) },
            stop = { helper.stop(leaseId) },
        )
        return LinuxHelperLease(leaseId, lease)
    }

    fun createFptnTunLease(): LinuxHelperLease {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux FPTN TUN provisioning can only run on Linux"
        }
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        val routeLease = activateLinuxRouteLease(
            start = {
                helper.startFptnTun(
                    leaseId,
                    "{\"version\":1,\"mode\":\"fptn-tun\",\"interfaceName\":\"$FPTN_INTERFACE_NAME\"}",
                )
            },
            stop = { helper.stop(leaseId) },
        )
        return LinuxHelperLease(leaseId, routeLease)
    }

    override fun activate(plan: RoutePlan): AutoCloseable {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux route configurator can only run on Linux"
        }
        require(plan.interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) {
            "Invalid Linux interface name"
        }
        require(plan.fwmark == REQUIRED_FWMARK) {
            "Linux route plans must use fwmark $REQUIRED_FWMARK"
        }

        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        return activateLinuxRouteLease(
            start = { helper.start(leaseId, plan.toHelperJson()) },
            stop = { helper.stop(leaseId) },
        )
    }

    private fun RoutePlan.toHelperJson(): String = buildString {
        append('{')
        append("\"version\":").append(version).append(',')
        append("\"mode\":\"routes\",")
        append("\"interfaceName\":").append(jsonString(interfaceName)).append(',')
        append("\"addresses\":").append(jsonArray(addresses)).append(',')
        append("\"mtu\":").append(mtu).append(',')
        append("\"fwmark\":").append(REQUIRED_FWMARK).append(',')
        append("\"tunnelRoutes\":").append(jsonArray(tunnelRoutes)).append(',')
        append("\"bypassRoutes\":").append(jsonArray(bypassRoutes)).append(',')
        append("\"bypassLan\":").append(bypassLan).append(',')
        append("\"dnsServers\":").append(jsonArray(dnsServers)).append(',')
        append("\"externalTunnel\":").append(externalTunnel)
        append(',')
        append("\"bridgeRouteTables\":").append(bridgeRouteTables.joinToString(prefix = "[", postfix = "]"))
        append('}')
    }

    private fun jsonArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { jsonString(it) }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }

    private class NetHelperRunner {
        @Volatile
        private var unfinishedProcess: Process? = null

        fun start(leaseId: String, jsonPlan: String) {
            run(listOf("start", leaseId), jsonPlan)
        }

        fun startFptnTun(leaseId: String, request: String) {
            run(listOf("start-fptn-tun", leaseId), request)
        }

        fun startUrnetworkTun(leaseId: String, request: String) {
            run(listOf("start-urnetwork-tun", leaseId), request)
        }

        fun startSingboxTun(leaseId: String, request: String) {
            run(listOf("start-singbox-tun", leaseId), request)
        }

        fun stop(leaseId: String) {
            unfinishedProcess?.let { process ->
                if (!terminateLinuxHelperProcess(process)) {
                    throw RouteConfigurationException(
                        "Linux network helper did not stop; route cleanup must be retried",
                    )
                }
                unfinishedProcess = null
            }
            run(listOf("stop", leaseId), null)
        }

        private fun run(arguments: List<String>, stdin: String?) {
            val process = try {
                ProcessBuilder(PKEXEC, HELPER, *arguments.toTypedArray())
                    .redirectErrorStream(true)
                    .start()
            } catch (failure: IOException) {
                throw RouteConfigurationException(
                    "Could not start pkexec Linux network helper; install the ozero-net-helper package",
                    failure,
                )
            }

            val outputFuture = CompletableFuture.supplyAsync {
                process.inputStream.reader(StandardCharsets.UTF_8).use(::readBoundedOutput)
            }

            try {
                if (stdin != null) {
                    process.outputStream.writer(StandardCharsets.UTF_8).use { writer ->
                        writer.write(stdin)
                        writer.write('\n'.code)
                    }
                } else {
                    process.outputStream.close()
                }
                if (!process.waitFor(COMMAND_TIMEOUT.seconds, TimeUnit.SECONDS)) {
                    if (!terminateLinuxHelperProcess(process)) unfinishedProcess = process
                    throw RouteConfigurationException("Linux network helper timed out")
                }
            } catch (failure: InterruptedException) {
                if (!terminateLinuxHelperProcess(process)) unfinishedProcess = process
                Thread.currentThread().interrupt()
                throw RouteConfigurationException("Linux network helper was interrupted", failure)
            } catch (failure: IOException) {
                if (!terminateLinuxHelperProcess(process)) unfinishedProcess = process
                throw RouteConfigurationException("Could not send the route plan to the Linux network helper", failure)
            }

            val output = runCatching { outputFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
            val exitCode = process.exitValue()
            if (pkexecDidNotRunCommand(exitCode)) {
                throw RouteConfigurationException(
                    "Linux privilege authorization was not granted; the network helper did not run",
                    helperDidNotRun = true,
                )
            }
            if (exitCode != 0) {
                val detail = output.trim().take(MAX_ERROR_CHARS)
                throw RouteConfigurationException(
                    "Linux network helper exited with status $exitCode" +
                        if (detail.isEmpty()) "" else ": $detail",
                )
            }
        }

        private fun readBoundedOutput(reader: java.io.Reader): String {
            val retained = StringBuilder()
            val buffer = CharArray(1024)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                val remaining = MAX_ERROR_CHARS - retained.length
                if (remaining > 0) retained.append(buffer, 0, minOf(count, remaining))
            }
            return retained.toString()
        }

        companion object {
            private const val PKEXEC = "/usr/bin/pkexec"
            private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
            private const val MAX_ERROR_CHARS = 4096
            private val COMMAND_TIMEOUT = Duration.ofSeconds(60)
        }
    }

    private companion object {
        const val REQUIRED_FWMARK = 438
        const val FPTN_INTERFACE_NAME = "ozero-fptn"
    }
}

class LinuxHelperLease internal constructor(
    val leaseId: String,
    private val delegate: AutoCloseable,
) : AutoCloseable {
    init {
        require(
            leaseId.length == 36 &&
                runCatching {
                    UUID.fromString(leaseId).toString() == leaseId
                }.getOrDefault(false)
        ) {
            "Invalid Linux helper lease identifier"
        }
    }

    override fun close() = delegate.close()

    override fun toString(): String = "LinuxHelperLease([redacted])"
}

internal fun terminateLinuxHelperProcess(
    process: Process,
    gracefulWaitMillis: Long = 2_000,
    forcedWaitMillis: Long = 2_000,
): Boolean {
    require(gracefulWaitMillis >= 0 && forcedWaitMillis >= 0)
    if (!process.isAlive) return true
    process.destroy()
    if (process.waitFor(gracefulWaitMillis, TimeUnit.MILLISECONDS)) return true
    process.destroyForcibly()
    return process.waitFor(forcedWaitMillis, TimeUnit.MILLISECONDS)
}

internal fun activateLinuxRouteLease(start: () -> Unit, stop: () -> Unit): AutoCloseable {
    val lease = object : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            stop()
            closed = true
        }
    }
    try {
        start()
        return lease
    } catch (failure: Throwable) {
        if (failure is RouteConfigurationException && failure.helperDidNotRun) throw failure
        val wasInterrupted = Thread.interrupted()
        var cleanupFailure: Throwable? = null
        try {
            try {
                lease.close()
            } catch (error: Throwable) {
                cleanupFailure = error
                if (error !== failure) failure.addSuppressed(error)
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
        if (cleanupFailure != null) {
            throw RouteConfigurationException(
                "Linux route activation failed and cleanup is incomplete; retry is required",
                failure,
                lease,
            )
        }
        if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
        throw RouteConfigurationException(
            "Linux route helper could not activate the lease; partial state was rolled back",
            failure,
        )
    }
}

internal fun pkexecDidNotRunCommand(exitCode: Int): Boolean = exitCode == PKEXEC_AUTHORIZATION_DENIED ||
    exitCode == PKEXEC_ERROR

private const val PKEXEC_AUTHORIZATION_DENIED = 126
private const val PKEXEC_ERROR = 127
