package ru.ozero.desktop.vpn.routing

import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.validateLinuxHelperInterfaceName
import ru.ozero.desktop.vpn.linux.validateLinuxHelperLeaseId

/**
 * Delegates privileged TUN and route ownership to the versioned, lease-based root helper.
 * The desktop process never edits routes directly and never invokes a shell.
 */
class LinuxRouteConfigurator : RouteConfigurator {
    fun cancelPendingStart(): Boolean = runCatching {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(
            setOf("routes", "singbox-tun", "fptn-tun", "urnetwork-tun"),
        )
    }.getOrDefault(false)

    internal fun createStartupGuardLease(): LinuxStartupGuardLease {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux startup protection can only run on Linux"
        }
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        val lease = activateLinuxRouteLease(
            start = { helper.startStartupGuard(leaseId) },
            stop = { helper.stop(leaseId) },
        )
        return LinuxStartupGuardLease(leaseId, lease)
    }

    fun createSingboxPolicyTunLease(
        addresses: List<String>,
        mtu: Int,
        parentLeaseId: String? = null,
        groupedParentLeaseIds: List<String> = emptyList(),
        byeDpiLeaseId: String? = null,
    ): AutoCloseable {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux sing-box TUN provisioning can only run on Linux"
        }
        require(isSupportedSingboxTunAddresses(addresses)) {
            "Linux sing-box TUN addresses must match the helper-owned policy interface"
        }
        require(mtu == RoutePlan.SINGBOX_TUN_MTU) {
            "Linux sing-box TUN MTU must match the helper-owned policy interface"
        }
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        require(parentLeaseId == null || groupedParentLeaseIds.isEmpty())
        require(
            groupedParentLeaseIds.size <= RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_COUNT &&
                groupedParentLeaseIds.distinct().size == groupedParentLeaseIds.size
        )
        groupedParentLeaseIds.forEach(::validateLinuxHelperLeaseId)
        val request = buildString {
            append("{\"version\":1,\"mode\":\"singbox-tun\",\"interfaceName\":\"ozero-sbox\",\"addresses\":")
            append(jsonArray(addresses))
            append(",\"mtu\":").append(mtu)
            parentLeaseId?.let {
                validateLinuxHelperLeaseId(it)
                append(",\"parentLeaseId\":").append(jsonString(it))
            }
            if (groupedParentLeaseIds.isNotEmpty()) {
                append(",\"parentLeaseIds\":").append(jsonArray(groupedParentLeaseIds))
            }
            byeDpiLeaseId?.let {
                validateLinuxHelperLeaseId(it)
                append(",\"byeDpiLeaseId\":").append(jsonString(it))
            }
            append('}')
        }
        return activateLinuxRouteLease(
            start = { helper.startSingboxTun(leaseId, request) },
            stop = { helper.stop(leaseId) },
        )
    }

    fun createUrnetworkTunLease(addresses: List<String>, mtu: Int, policyGroupId: String? = null): LinuxHelperLease {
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
            append(",\"mtu\":").append(mtu)
            appendPolicyGroup(policyGroupId)
            append('}')
        }
        val lease = activateLinuxRouteLease(
            start = { helper.startUrnetworkTun(leaseId, request) },
            stop = { helper.stop(leaseId) },
        )
        return LinuxHelperLease(leaseId, lease)
    }

    fun createFptnTunLease(policyGroupId: String? = null): LinuxHelperLease {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux FPTN TUN provisioning can only run on Linux"
        }
        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        val routeLease = activateLinuxRouteLease(
            start = {
                helper.startFptnTun(
                    leaseId,
                    buildString {
                        append("{\"version\":1,\"mode\":\"fptn-tun\",\"interfaceName\":\"$FPTN_INTERFACE_NAME\"")
                        appendPolicyGroup(policyGroupId)
                        append('}')
                    },
                )
            },
            stop = { helper.stop(leaseId) },
        )
        return LinuxHelperLease(leaseId, routeLease)
    }

    private fun StringBuilder.appendPolicyGroup(policyGroupId: String?) {
        policyGroupId?.let {
            validateLinuxHelperLeaseId(it)
            append(",\"policyGroupId\":").append(jsonString(it))
        }
    }

    override fun activate(plan: RoutePlan): AutoCloseable = activateWithGuard(plan, null)

    internal fun activateGuarded(plan: RoutePlan, guard: LinuxStartupGuardLease): AutoCloseable {
        require(!plan.consentHandover && plan.bridgeRouteTables.isEmpty()) {
            "Unscoped startup protection cannot hand over a foreign VPN or native Bridge parent."
        }
        require(!plan.externalTunnel || plan.interfaceName == RoutePlan.SINGBOX_LINUX_INTERFACE) {
            "Startup protection requires separately scoped native transport."
        }
        return activateWithGuard(plan, guard.activeId())
    }

    private fun activateWithGuard(plan: RoutePlan, startupGuardId: String?): AutoCloseable {
        require(plan.policyGroupId == null) { "An egress group cannot own system routes." }
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux route configurator can only run on Linux"
        }
        validateLinuxHelperInterfaceName(plan.interfaceName)
        require(plan.fwmark == REQUIRED_FWMARK) {
            "Linux route plans must use fwmark $REQUIRED_FWMARK"
        }
        require(plan.consentHandover == (plan.handoverIdentity != null)) {
            "Linux VPN handover consent requires one confirmed interface owner."
        }

        val leaseId = UUID.randomUUID().toString()
        val helper = NetHelperRunner()
        return activateLinuxRouteLease(
            start = { helper.start(leaseId, plan.toHelperJson(startupGuardId)) },
            stop = { helper.stop(leaseId) },
        )
    }

    private fun RoutePlan.toHelperJson(startupGuardId: String?): String = buildString {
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
        if (externalTunnel && interfaceName == RoutePlan.SINGBOX_LINUX_INTERFACE && bypassLan) {
            // The Linux helper also guards cached FakeIP destinations on IPv4-only tunnels.
            append("\"policyFakeIpV6\":true,")
        }
        append("\"dnsServers\":").append(jsonArray(dnsServers)).append(',')
        append("\"externalTunnel\":").append(externalTunnel)
        append(',')
        append("\"bridgeRouteTables\":").append(bridgeRouteTables.joinToString(prefix = "[", postfix = "]"))
        append(',')
        append("\"consentHandover\":").append(consentHandover)
        handoverIdentity?.let { identity ->
            append(",\"handoverIdentity\":{")
            append("\"interfaceName\":").append(jsonString(identity.interfaceName)).append(',')
            append("\"interfaceIndex\":").append(identity.interfaceIndex).append(',')
            append("\"manager\":").append(jsonString(identity.manager)).append('}')
        }
        startupGuardId?.let { append(",\"startupGuardId\":").append(jsonString(it)) }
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
        fun start(leaseId: String, jsonPlan: String) {
            runStart(leaseId, jsonPlan)
        }

        fun startStartupGuard(leaseId: String) {
            val result = runStart(leaseId, "{\"version\":1,\"mode\":\"startup-guard\"}")
            if (!result.ready.isPlainReady) {
                throw RouteConfigurationException("Linux startup packet guard did not become ready")
            }
        }

        fun startFptnTun(leaseId: String, request: String) {
            runStart(leaseId, request)
        }

        fun startUrnetworkTun(leaseId: String, request: String) {
            runStart(leaseId, request)
        }

        fun startSingboxTun(leaseId: String, request: String) {
            runStart(leaseId, request)
        }

        fun stop(leaseId: String) {
            try {
                LinuxHelperSessionBroker.stop(leaseId, COMMAND_TIMEOUT.toMillis())
            } catch (failure: LinuxHelperBrokerException) {
                throw RouteConfigurationException(
                    "Linux network helper could not clean up the lease",
                    failure,
                )
            }
        }

        private fun runStart(leaseId: String, request: String): LinuxHelperSessionLease = try {
            LinuxHelperSessionBroker.start(leaseId, JSONObject(request), COMMAND_TIMEOUT.toMillis())
        } catch (failure: LinuxHelperBrokerException) {
            throw RouteConfigurationException(
                failure.message ?: "Linux network helper failed",
                failure,
                helperDidNotRun = failure.helperDidNotRun,
            )
        }

        companion object {
            private val COMMAND_TIMEOUT = Duration.ofSeconds(60)
        }
    }

    private companion object {
        const val REQUIRED_FWMARK = 438
        const val FPTN_INTERFACE_NAME = "ozero-fptn"
    }
}

internal fun isSupportedSingboxTunAddresses(addresses: List<String>): Boolean =
    addresses == RoutePlan.SINGBOX_TUN_ADDRESSES || addresses == RoutePlan.SINGBOX_TUN_ADDRESSES.take(1)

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

/** Logical attempt owner; the root packet gate may temporarily hand off to an exact route lease. */
internal class LinuxStartupGuardLease(
    private val leaseId: String,
    private val delegate: AutoCloseable,
) : AutoCloseable {
    private var stopping = false
    private var released = false

    init {
        validateLinuxHelperLeaseId(leaseId)
    }

    @Synchronized
    internal fun activeId(): String {
        check(!stopping) { "Linux startup protection is stopping or already released" }
        return leaseId
    }

    @Synchronized
    override fun close() {
        if (released) return
        stopping = true
        delegate.close()
        released = true
    }

    override fun toString(): String = "LinuxStartupGuardLease([redacted])"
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
        if (rollbackLinuxRouteLease(lease, failure) != null) {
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

private fun rollbackLinuxRouteLease(lease: AutoCloseable, failure: Throwable): Throwable? {
    val wasInterrupted = Thread.interrupted()
    var cleanupFailure: Throwable? = null
    try {
        lease.close()
    } catch (error: Throwable) {
        cleanupFailure = error
        if (error !== failure) failure.addSuppressed(error)
    } finally {
        if (wasInterrupted) Thread.currentThread().interrupt()
    }
    return cleanupFailure
}

internal fun pkexecDidNotRunCommand(exitCode: Int): Boolean = exitCode == PKEXEC_AUTHORIZATION_DENIED ||
    exitCode == PKEXEC_ERROR

private const val PKEXEC_AUTHORIZATION_DENIED = 126
private const val PKEXEC_ERROR = 127
