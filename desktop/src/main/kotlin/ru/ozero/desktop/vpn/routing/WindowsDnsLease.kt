package ru.ozero.desktop.vpn.routing

/** DNS state for both address families on one Windows tunnel interface. Empty means system/DHCP defaults. */
internal data class WindowsDnsSnapshot(
    val ipv4: List<String>,
    val ipv6: List<String>,
)

internal interface WindowsDnsBackend {
    fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot
    fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>)
}

/** Durable before-change record used by the installed network service to recover after a crash. */
internal interface WindowsDnsRecoveryJournal {
    fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot)
    fun clearAfterRestore(interfaceIndex: Int)
    fun recover(backend: WindowsDnsBackend)
}

/** Applies tunnel DNS only after taking an exact snapshot and retains restoration for retry on failure. */
internal class WindowsDnsLease private constructor(
    private val interfaceIndex: Int,
    private val previous: WindowsDnsSnapshot,
    private val backend: WindowsDnsBackend,
    private val recoveryJournal: WindowsDnsRecoveryJournal?,
) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        backend.set(interfaceIndex, previous.ipv4, previous.ipv6)
        check(backend.snapshot(interfaceIndex) == previous) {
            "Windows DNS settings could not be restored exactly"
        }
        recoveryJournal?.clearAfterRestore(interfaceIndex)
        closed = true
    }

    companion object {
        fun install(
            interfaceIndex: Int,
            servers: List<String>,
            backend: WindowsDnsBackend,
            recoveryJournal: WindowsDnsRecoveryJournal? = null,
        ): WindowsDnsLease {
            require(interfaceIndex > 0) { "Windows tunnel interface index must be positive" }
            val validated = servers.map { RouteInputs.ip(it).literal }.distinct()
            require(validated.isNotEmpty() && validated.size <= RoutePlan.MAX_DNS_SERVERS) {
                "FPTN must provide a bounded, non-empty DNS server list"
            }
            val desired = WindowsDnsSnapshot(
                ipv4 = validated.filter { RouteInputs.ip(it).family == 4 },
                ipv6 = validated.filter { RouteInputs.ip(it).family == 6 },
            )
            val previous = backend.snapshot(interfaceIndex)
            recoveryJournal?.recordBeforeMutation(interfaceIndex, previous)
            val lease = WindowsDnsLease(interfaceIndex, previous, backend, recoveryJournal)
            try {
                backend.set(interfaceIndex, desired.ipv4, desired.ipv6)
                check(backend.snapshot(interfaceIndex) == desired) {
                    "Windows tunnel DNS settings did not match negotiated FPTN DNS"
                }
                return lease
            } catch (failure: Throwable) {
                try {
                    lease.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw RouteConfigurationException(
                        "Windows DNS activation failed and previous settings could not be restored; cleanup is retained for retry",
                        failure,
                        lease,
                    )
                }
                if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
                throw RouteConfigurationException("Could not safely configure negotiated Windows tunnel DNS", failure)
            }
        }
    }
}
