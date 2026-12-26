package ru.ozero.desktop

import ru.ozero.desktop.vpn.core.KaringRestoreResult
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Records facts from existing handover and policy probe events without performing network operations. */
internal class DesktopConnectionEvidence(
    private val engineId: String,
    private val attempt: Long,
    private val run: String,
    private val emit: (String) -> Unit,
) {
    private var handover: String? = null
    private var internet: String? = null
    private var restore: String? = null
    private var policyEngine: String? = null
    private var step = 0

    @Synchronized
    fun policyEngine(value: String?) {
        policyEngine = value?.takeIf { it in policyEngines }
    }

    @Synchronized
    fun karingReleased(linux: Boolean) {
        if (linux && engineId in engines && handover != "confirmed") {
            handover = "confirmed"
            report("karing", "confirmed")
        }
    }

    @Synchronized
    fun karingRestoreFailed() {
        if (restore != "failed") {
            restore = "failed"
            report("restore", "failed")
        }
    }

    @Synchronized
    fun karingRestore(result: KaringRestoreResult) {
        when (result) {
            KaringRestoreResult.RESTORED -> if (engineId in engines) {
                restore = "confirmed"
                report("restore", "confirmed")
            }
            KaringRestoreResult.FAILED -> karingRestoreFailed()
            KaringRestoreResult.SKIPPED -> if (restore == null || restore == "unconfirmed") {
                restore = "finish_skipped"
                report("restore", "finish_skipped")
            }
        }
    }

    @Synchronized
    fun internetResult(
        linux: Boolean,
        expectedPolicyEngineId: String?,
        ownsVerifiedEvidence: Boolean,
        result: LinuxPolicyProbeResult?,
    ) {
        val status = when {
            !linux -> "not_linux"
            expectedPolicyEngineId == null -> "no_policy_tunnel"
            !matchesEngine(expectedPolicyEngineId) -> "engine_mismatch"
            result is LinuxPolicyProbeResult.Failed -> "probe_failed"
            result is LinuxPolicyProbeResult.Unavailable -> when (result.kind) {
                LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED -> "dns_unverified"
                LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE -> "endpoints_unreachable"
                LinuxPolicyProbeResult.UnavailableKind.CHECKER_UNAVAILABLE,
                LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS -> "probe_unavailable"
            }
            result !is LinuxPolicyProbeResult.Verified -> "probe_skipped"
            !ownsVerifiedEvidence -> "owner_unverified"
            else -> "confirmed"
        }
        if (internet != status) {
            internet = status
            report("https", status)
        }
    }

    @Synchronized
    fun finish() {
        if (handover == null) {
            handover = "unconfirmed"
            report("karing", "unconfirmed")
        }
        if (internet == null) {
            internet = "not_checked"
            report("https", "not_checked")
        }
        if (restore == null) {
            restore = "unconfirmed"
            report("restore", "unconfirmed")
        }
    }

    private fun report(subject: String, status: String) {
        val safeEngine = engineId.takeIf { it in engines } ?: "OTHER"
        val policy = policyEngine ?: "none"
        val path = when (policy) {
            "byedpi-singbox" -> "chain"
            "none" -> "unknown"
            else -> "single"
        }
        val identity = "proof run=$run attempt=$attempt step=${++step} engineId=$safeEngine"
        emit("$identity policyEngine=$policy path=$path subject=$subject status=$status")
    }

    private fun matchesEngine(policyEngineId: String): Boolean = when (engineId) {
        "BYEDPI" -> policyEngineId in setOf("byedpi", "byedpi-singbox")
        "SINGBOX" -> policyEngineId in setOf("singbox", "byedpi-singbox")
        "WARP", "FPTN", "URNETWORK", "OPERA", "MASQUE", "GFVPN" ->
            policyEngineId.equals(engineId, ignoreCase = true)
        else -> false
    }

    private companion object {
        val engines = setOf("BYEDPI", "WARP", "FPTN", "URNETWORK", "SINGBOX", "OPERA", "MASQUE", "GFVPN")
        val policyEngines = setOf(
            "byedpi", "byedpi-singbox", "warp", "fptn", "urnetwork", "singbox", "opera", "masque", "gfvpn",
        )
    }
}
