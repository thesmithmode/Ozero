package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class InstalledLinuxHandoverHttpsEvidenceTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `each supported handover requires its own uniquely selected HTTPS scenario`() {
        val cases = listOf(
            Triple("OZERO_INSTALLED_POLICY_FPTN", "OZERO_INSTALLED_FPTN_HTTPS_LAB", "fptn"),
            Triple("OZERO_INSTALLED_POLICY_BYEDPI", "OZERO_INSTALLED_BYEDPI_HTTPS_LAB", "byedpi"),
            Triple("OZERO_INSTALLED_POLICY_GFVPN_SECONDARY", "OZERO_INSTALLED_GFVPN_HTTPS_LAB", "gfvpn"),
            Triple("OZERO_INSTALLED_SINGBOX_HTTPS_LAB", "OZERO_INSTALLED_SINGBOX_HTTPS_LAB", "singbox"),
            Triple("OZERO_INSTALLED_WARP_FIXTURE_HTTPS", "OZERO_INSTALLED_WARP_FIXTURE_HTTPS", "warp"),
            Triple(
                "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB",
                "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB",
                "urnetwork",
            ),
            Triple("OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "opera"),
            Triple("OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "masque"),
        )
        cases.forEach { (selector, proof, engine) ->
            val env = mutableMapOf(selector to "1", proof to "1")
            if (engine == "opera" || engine == "masque") env["OZERO_INSTALLED_POLICY_NATIVE_ENGINE"] = engine
            assertEquals(engine, installedHandoverHttpsScenario(env::get).engine)
            assertEquals(proof, installedHandoverHttpsScenario(env::get).flag)
            if (selector != proof) {
                env.remove(proof)
                assertThrows(IllegalStateException::class.java) { installedHandoverHttpsScenario(env::get) }
            }
        }
    }

    @Test
    fun `conflicting selections and unrelated proof flags are rejected`() {
        val base = mapOf("OZERO_INSTALLED_POLICY_FPTN" to "1", "OZERO_INSTALLED_FPTN_HTTPS_LAB" to "1")
        for (extra in listOf(
            "OZERO_INSTALLED_POLICY_BYEDPI", "OZERO_INSTALLED_POLICY_GFVPN_SECONDARY",
            "OZERO_INSTALLED_SINGBOX_HTTPS_LAB", "OZERO_INSTALLED_GFVPN_HTTPS_LAB",
            "OZERO_INSTALLED_STATIC_DNS_PROOF_LAB", "OZERO_INSTALLED_POLICY_GROUPS",
        )) {
            val flags = base + (extra to "1")
            assertThrows(RuntimeException::class.java) { installedHandoverHttpsScenario(flags::get) }
        }
        assertThrows(RuntimeException::class.java) { installedHandoverHttpsScenario { null } }
        val wrongNative = mapOf(
            "OZERO_INSTALLED_POLICY_NATIVE_HTTPS" to "1", "OZERO_INSTALLED_POLICY_NATIVE_ENGINE" to "warp",
        )
        assertThrows(IllegalStateException::class.java) { installedHandoverHttpsScenario(wrongNative::get) }
    }

    @Test
    fun `receipt requires a fresh successful read for the selected probe`() = runBlocking<Unit> {
        val directory = Files.createDirectory(root.resolve("control"))
        val flag = "fixture"
        InstalledHandoverHttpsEvidence.capture(flag, directory) {
            Files.writeString(directory.resolve("result"), "ok")
            awaitInstalledHttpsProbe(flag, "control", "fixture", { "1" }, root)
        }
        Files.delete(directory.resolve("ready"))
        Files.delete(directory.resolve("result"))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledHandoverHttpsEvidence.capture(flag, directory) {} }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                InstalledHandoverHttpsEvidence.capture(flag, directory) {
                    awaitInstalledHttpsProbe(flag, "control", "fixture", { null }, root)
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                InstalledHandoverHttpsEvidence.capture(flag, directory) {
                    Files.writeString(directory.resolve("result"), "failed")
                    awaitInstalledHttpsProbe(flag, "control", "fixture", { "1" }, root)
                }
            }
        }
        Files.delete(directory.resolve("ready"))
        Files.delete(directory.resolve("result"))
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                InstalledHandoverHttpsEvidence.capture(flag, directory) {
                    Files.writeString(directory.resolve("result"), "ok")
                    awaitInstalledHttpsProbe("other", "control", "fixture", { "1" }, root)
                }
            }
        }
        Files.delete(directory.resolve("ready"))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledHandoverHttpsEvidence.capture(flag, directory) {} }
        }
    }
}
