package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class MainGfVpnRuntimeFailureTest : MainDesktopActionFixture() {
    private val allocations = AtomicInteger()

    override fun createGfVpnController(store: DesktopGfVpnSettingsStore): DesktopGfVpnController {
        val runtime = GfVpnV2Runtime(
            resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
            createWorkspace = {
                allocations.incrementAndGet()
                throw IOException("Synthetic workspace allocation failed")
            },
            osName = "Linux",
            architecture = "amd64",
        )
        val resolve: (List<String>) -> Map<String, List<String>> = { hosts ->
            hosts.associateWith { listOf("192.0.2.2") }
        }
        return DesktopGfVpnController(
            store = store, runtime = { runtime }, resolveIpv4 = resolve, resolveDual = resolve,
        )
    }

    @Test
    fun `runtime allocation failure keeps its diagnostic and permits a new attempt`() {
        with(desktop) {
            gfVpnSettings = GfVpnV2Settings(manualLinks = "trojan://fixture@node.example:443#Fixture")
            repeat(2) {
                val result = startGfVpnEngine(false).get(5, TimeUnit.SECONDS)
                assertTrue(result is DesktopEngineStartOutcome.Failed)
                assertEquals(
                    "Не удалось подготовить runtime gfVPN.", (result as DesktopEngineStartOutcome.Failed).message,
                )
                assertTrue(result.cleanupComplete)
                assertNull(policyRuntime.currentPolicySession)
            }
            assertEquals(2, allocations.get())
            awaitUi {
                desktopLogStore.readRecent().any { "Synthetic workspace allocation failed" in it }
            }
        }
    }
}
