package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path

internal data class InstalledHandoverHttpsScenario(val engine: String, val flag: String, val directory: String)

/** Match the selection order of exerciseSelected, but reject every ambiguous fixture combination. */
internal fun installedHandoverHttpsScenario(env: (String) -> String?): InstalledHandoverHttpsScenario {
    fun enabled(flag: String) = env(flag) == "1"
    check(!enabled("OZERO_INSTALLED_STATIC_DNS_PROOF_LAB") && !enabled("OZERO_INSTALLED_POLICY_GROUPS"))
    val scenarios = listOf(
        "OZERO_INSTALLED_WARP_FIXTURE_HTTPS" to
            InstalledHandoverHttpsScenario("warp", "OZERO_INSTALLED_WARP_FIXTURE_HTTPS", "warp-https-control"),
        "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB" to
            InstalledHandoverHttpsScenario(
                "urnetwork", "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB", "urnetwork-fixture-https-control",
            ),
        "OZERO_INSTALLED_POLICY_NATIVE_HTTPS" to InstalledHandoverHttpsScenario(
            env("OZERO_INSTALLED_POLICY_NATIVE_ENGINE").orEmpty(),
            "OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "native-https-control",
        ),
        "OZERO_INSTALLED_POLICY_BYEDPI" to
            InstalledHandoverHttpsScenario("byedpi", "OZERO_INSTALLED_BYEDPI_HTTPS_LAB", "byedpi-https-control"),
        "OZERO_INSTALLED_POLICY_FPTN" to
            InstalledHandoverHttpsScenario("fptn", "OZERO_INSTALLED_FPTN_HTTPS_LAB", "fptn-https-control"),
        "OZERO_INSTALLED_POLICY_GFVPN_SECONDARY" to
            InstalledHandoverHttpsScenario("gfvpn", "OZERO_INSTALLED_GFVPN_HTTPS_LAB", "https-control"),
        "OZERO_INSTALLED_SINGBOX_HTTPS_LAB" to
            InstalledHandoverHttpsScenario("singbox", "OZERO_INSTALLED_SINGBOX_HTTPS_LAB", "singbox-https-control"),
    )
    val selected = scenarios.filter { enabled(it.first) }.single().second
    if (enabled("OZERO_INSTALLED_POLICY_NATIVE_HTTPS")) check(selected.engine in setOf("opera", "masque"))
    check(selected.engine in setOf("warp", "urnetwork", "opera", "masque", "byedpi", "fptn", "gfvpn", "singbox"))
    check(scenarios.map { it.second.flag }.distinct().filter(::enabled) == listOf(selected.flag))
    return selected
}

/** Only the existing HTTPS probe can record successful evidence for a scoped handover. */
internal object InstalledHandoverHttpsEvidence {
    private val lock = Any()
    private var active: String? = null
    private var recorded = false

    suspend fun <T> capture(flag: String, directory: Path, block: suspend () -> T): T {
        check(Files.isDirectory(directory))
        check(!Files.exists(directory.resolve("ready")) && !Files.exists(directory.resolve("result")))
        synchronized(lock) {
            check(active == null)
            active = flag
            recorded = false
        }
        try {
            val result = block()
            synchronized(lock) { check(recorded) { "Handover HTTPS evidence was not observed" } }
            return result
        } finally {
            synchronized(lock) {
                active = null
                recorded = false
            }
        }
    }

    fun record(flag: String) = synchronized(lock) {
        val expected = active ?: return@synchronized
        check(expected == flag && !recorded) { "Unexpected handover HTTPS evidence" }
        recorded = true
    }
}
