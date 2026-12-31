package ru.ozero.desktop.engines.gfvpn

import java.util.Locale
import ru.ozero.desktop.vpn.core.SocksCredentials

internal fun recordedTrafficProbe(
    onStart: () -> Unit,
    probe: (Int, SocksCredentials) -> Boolean,
): (Int, SocksCredentials) -> Boolean = { port, credentials ->
    onStart()
    probe(port, credentials)
}

internal data class XhttpGroupProfile(val identity: String, val address: String, val port: Int)

internal class XhttpBatchStatus {
    private var started = false
    private var accepted = false

    fun check(validate: () -> Unit) {
        started = true
        accepted = false
        validate()
        accepted = true
    }

    fun diagnostic(group: String): String =
        "XHTTP_BATCH synthetic $group started=${if (started) 1 else 0} accepted=${if (accepted) 1 else 0}"
}

internal class XhttpGroupReport(
    private val lines: Int,
    private val profiles: List<XhttpGroupProfile>?,
    private val acceptedChecked: Set<String>,
    private val accepted: Set<String>,
    private val transferredChecked: Set<String>,
    private val transferred: Set<String>,
) {
    private data class Counts(
        val profiles: Int,
        val endpoints: Int,
        val parsed: Int,
        val accepted: Int,
        val acceptedFailed: Int,
        val acceptedUnchecked: Int,
        val transferred: Int,
        val transferredFailed: Int,
        val transferredUnchecked: Int,
    )

    private fun counts(): Counts? {
        val parsed = profiles ?: return null
        require(lines >= parsed.size)
        val identities = parsed.map { it.identity }.toSet()
        val acceptedChecks = acceptedChecked.intersect(identities)
        val acceptedSuccess = accepted.intersect(acceptedChecks)
        val transferChecks = transferredChecked.intersect(acceptedSuccess)
        val transferSuccess = transferred.intersect(transferChecks)
        return Counts(
            identities.size, parsed.map { it.address to it.port }.toSet().size, parsed.size,
            acceptedSuccess.size, acceptedChecks.size - acceptedSuccess.size, identities.size - acceptedChecks.size,
            transferSuccess.size, transferChecks.size - transferSuccess.size, identities.size - transferChecks.size,
        )
    }

    override fun toString(): String {
        val c = counts() ?: return "lines=$lines profiles=not checked endpoints=not checked parsed=not checked " +
            "accepted=not checked transferred=not checked"
        return "lines=$lines profiles=${stage(c.profiles)} endpoints=${c.endpoints} parsed=${stage(c.parsed)} " +
            "accepted=${stage(c.accepted)} failed=${c.acceptedFailed} unchecked=${c.acceptedUnchecked} " +
            "transferred=${stage(c.transferred)} failed=${c.transferredFailed} unchecked=${c.transferredUnchecked}"
    }

    fun legacy(): String? {
        val c = counts() ?: return null
        if (c.endpoints != 1) return null
        return "lines=$lines profiles=${c.profiles} endpoints=1 parsed=${c.parsed}/$lines " +
            "accepted=${c.accepted}/$lines transferred=${c.transferred}/$lines"
    }

    fun diagnostic(group: String): String {
        val observed = counts()
        val c = observed ?: Counts(0, 0, 0, 0, 0, 0, 0, 0, 0)
        val known = if (observed == null) 0 else 1
        val percentageAvailable = if (known == 1 && lines > 0) 1 else 0
        return "XHTTP_DIAGNOSTIC synthetic $group known=$known lines=$lines profiles=${c.profiles} " +
            "profiles_pct=${percent(c.profiles)} endpoints=${c.endpoints} parsed=${c.parsed} " +
            "parsed_pct=${percent(c.parsed)} accepted=${c.accepted} accepted_pct=${percent(c.accepted)} " +
            "accepted_failed=${c.acceptedFailed} accepted_unchecked=${c.acceptedUnchecked} " +
            "transferred=${c.transferred} transferred_pct=${percent(c.transferred)} " +
            "transferred_failed=${c.transferredFailed} transferred_unchecked=${c.transferredUnchecked} " +
            "percentage_available=$percentageAvailable"
    }

    private fun percent(count: Int): String =
        "%.2f".format(Locale.ROOT, if (lines == 0) 0.0 else count * 100.0 / lines)

    private fun stage(count: Int): String =
        if (lines == 0) "$count (no data)" else "$count (${"%.2f".format(Locale.ROOT, count * 100.0 / lines)}%)"
}
