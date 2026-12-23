package ru.ozero.desktop.vpn.routing

/** Effective servers and independently observed assignment mode for each address family. */
internal data class WindowsDnsSnapshot(
    val ipv4: List<String>,
    val ipv6: List<String>,
    val ipv4Automatic: Boolean = ipv4.isEmpty(),
    val ipv6Automatic: Boolean = ipv6.isEmpty(),
) {
    val configuredV4: List<String> get() = if (ipv4Automatic) emptyList() else ipv4
    val configuredV6: List<String> get() = if (ipv6Automatic) emptyList() else ipv6

    fun sameConfiguration(other: WindowsDnsSnapshot): Boolean =
        configuredV4 == other.configuredV4 && configuredV6 == other.configuredV6
}

internal fun WindowsDnsSnapshot.validate() {
    require((ipv4Automatic || ipv4.isNotEmpty()) && (ipv6Automatic || ipv6.isNotEmpty())) {
        "Static Windows DNS configuration has no servers"
    }
    require(ipv4.size <= RoutePlan.MAX_DNS_SERVERS && ipv6.size <= RoutePlan.MAX_DNS_SERVERS) {
        "Too many Windows DNS addresses"
    }
    require(ipv4.all { RouteInputs.ip(it).family == 4 } && ipv6.all { RouteInputs.ip(it).family == 6 }) {
        "Windows DNS address family mismatch"
    }
}

internal data class WindowsDnsOwner(val index: Int, val guid: String, val name: String)

internal data class WindowsDnsRecord(
    val owner: WindowsDnsOwner,
    val previous: WindowsDnsSnapshot,
    val desired: WindowsDnsSnapshot,
    val previousModeKnown: Boolean = true,
)

internal interface WindowsDnsBackend {
    fun owner(interfaceIndex: Int, expectedName: String): WindowsDnsOwner =
        throw UnsupportedOperationException("DNS adapter identity is unavailable")

    fun isGone(owner: WindowsDnsOwner): Boolean = false

    fun apply(record: WindowsDnsRecord) {
        check(owner(record.owner.index, record.owner.name) == record.owner) { "DNS adapter identity changed" }
        set(record.owner.index, record.desired.configuredV4, record.desired.configuredV6)
    }

    /** Production implementations must revalidate identity and expected state at mutation time. */
    fun restore(record: WindowsDnsRecord) {
        check(owner(record.owner.index, record.owner.name) == record.owner) { "DNS adapter identity changed" }
        check(record.previousModeKnown) { "Old DNS journal did not record automatic or static assignment" }
        val current = snapshot(record.owner.index)
        fun owned(current: List<String>, previous: List<String>, desired: List<String>) =
            current == previous || current == desired
        check(
            owned(current.configuredV4, record.previous.configuredV4, record.desired.configuredV4) &&
                owned(current.configuredV6, record.previous.configuredV6, record.desired.configuredV6),
        ) { "DNS settings changed externally" }
        if (!current.sameConfiguration(record.previous)) {
            set(record.owner.index, record.previous.configuredV4, record.previous.configuredV6)
        }
    }

    fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot
    fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>): Unit =
        throw UnsupportedOperationException("Unowned DNS writes are forbidden")
}

/** Durable before-change record used by the installed network service to recover after a crash. */
internal interface WindowsDnsRecoveryJournal {
    fun recordOwned(record: WindowsDnsRecord) = recordBeforeMutation(record.owner.index, record.previous)
    fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot)
    fun clearAfterRestore(interfaceIndex: Int)
    fun recover(backend: WindowsDnsBackend)
}

/** Applies tunnel DNS only after taking an exact snapshot and retains restoration for retry on failure. */
internal class WindowsDnsLease private constructor(
    private val record: WindowsDnsRecord,
    private val backend: WindowsDnsBackend,
    private val recoveryJournal: WindowsDnsRecoveryJournal?,
) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        if (!backend.isGone(record.owner)) {
            backend.restore(record)
            check(backend.snapshot(record.owner.index).sameConfiguration(record.previous)) {
                "Windows DNS settings could not be restored exactly"
            }
        }
        recoveryJournal?.clearAfterRestore(record.owner.index)
        closed = true
    }

    companion object {
        fun install(
            interfaceIndex: Int,
            servers: List<String>,
            backend: WindowsDnsBackend,
            recoveryJournal: WindowsDnsRecoveryJournal? = null,
            tunnelName: String = "",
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
            val owner = backend.owner(interfaceIndex, tunnelName)
            val previous = backend.snapshot(interfaceIndex)
            val record = WindowsDnsRecord(owner, previous, desired)
            recoveryJournal?.recordOwned(record)
            val lease = WindowsDnsLease(record, backend, recoveryJournal)
            try {
                backend.apply(record)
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
                        "Windows DNS activation failed and previous settings could not be restored; " +
                            "cleanup is retained for retry",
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
