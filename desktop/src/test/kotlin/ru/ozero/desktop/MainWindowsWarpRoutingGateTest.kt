package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@EnabledOnOs(OS.WINDOWS)
internal class MainWindowsWarpRoutingGateTest : MainDesktopActionFixture() {
    private val starts = AtomicInteger()
    private val routeChecks = AtomicInteger()

    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ ->
            starts.incrementAndGet()
            DesktopWarpConnection.StartupOutcome.Failed(IOException("offline fixture"))
        },
        egressStartupOutcomeProvider = { _, _ ->
            starts.incrementAndGet()
            DesktopWarpConnection.StartupOutcome.Failed(IOException("offline fixture"))
        },
    )

    @Test
    fun `manual WARP reports the policy restriction before handover while Auto still filters it`() {
        val slot = localWarpSlot("Local")
        with(desktop) {
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            takeoverRouteSnapshot = {
                routeChecks.incrementAndGet()
                emptySet()
            }
            userPreferences = userPreferences.copy(
                languageTag = "ru", manualEngineId = "WARP", engineAutoPriority = listOf("WARP"),
            )
            assertNull(manualEngineSetupMessage("WARP"))
            assertTrue(routingEditor.applyFullTunnelPreset())
            assertTrue(routingEditor.setDnsProvider(DnsProvider.QUAD9))
            assertManualRestriction(expectedEvents = 1)
            assertTrue(routingEditor.setDnsProvider(DnsProvider.ENGINE))
            assertTrue(
                routingEditor.insert(
                    RoutingGroup(
                        "example", "Example", true, RoutingGroupAction.Block,
                        RoutingGroupSources(domains = listOf("example.org")),
                    ),
                ),
            )
            assertManualRestriction(expectedEvents = 2)
            userPreferences = userPreferences.copy(manualEngineId = null)
            connectDesktopEngine()
            awaitUi { !autoConnectPending && profileError != null }
            assertTrue(profileError.orEmpty().contains("Нет настроенного протокола"))
            assertEquals(0, starts.get())
            assertEquals(0, routeChecks.get())
            assertTrue(routingEditor.applyFullTunnelPreset())
            assertTrue(isWindowsStandaloneWarpConfig(routingEditor.config))
            assertTrue(desktopEngineAvailable("WARP"))
            assertNull(desktopRoutingSetupFailure("WARP"))
        }
    }

    private fun DesktopAppState.assertManualRestriction(expectedEvents: Int) {
        connectDesktopEngine()
        assertEquals(
            "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. " +
                "Уберите WARP из правил или выберите отдельный полный туннель WARP.",
            profileError,
        )
        assertFalse(autoConnectPending)
        val entries = runBlocking {
            diagnosticQueue.awaitPending()
            desktopLogStore.readRecent()
        }
        val message = "connect_blocked reason=unsupported_warp_routing engine=WARP"
        assertEquals(expectedEvents, entries.count { message in it })
        val log = entries.joinToString("\n")
        assertTrue(log.contains(message))
        assertFalse(log.contains("198.51.100.11"))
        assertEquals(0, starts.get())
        assertEquals(0, routeChecks.get())
    }
}
