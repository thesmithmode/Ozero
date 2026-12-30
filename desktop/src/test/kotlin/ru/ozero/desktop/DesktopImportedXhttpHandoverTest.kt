package ru.ozero.desktop

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopImportedXhttpHandoverTest : MainDesktopActionFixture() {
    @Test
    fun `production preflight blocks handover when xray is missing`() = runBlocking {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val selected = DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        val missing = GfVpnV2Runtime({ null }, { error("Unexpected staging") }, "Linux", "amd64")
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val commands = mutableListOf<Boolean>()
        var starts = 0
        with(desktop) {
            subscriptionGroups = listOf(DesktopSubscriptionGroup("group", "Group", "", profiles = listOf(selected)))
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX", singboxSelectionId = "sb-${selected.id}", singboxAutoSelect = false,
            )
            val handover = KaringHandover(
                linuxPreflight = { owner }, snapshot = { setOf(owner) },
                send = {
                    commands += it
                    true
                }, windows = { false }, pause = { error("Unexpected disconnect") },
            )
            val reason = checkNotNull(karingStartupSetupFailure("SINGBOX") { missing })
            assertEquals(DesktopStrings.getExact("desktop_start_failed", "ru"), reason)
            assertEquals(
                DesktopStrings.getExact("desktop_start_failed", "en"),
                DesktopStartupNotice.reason(reason).render("en"),
            )
            val result = handover.start(
                consent = true, systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("SINGBOX") { missing } },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertEquals(0, starts)
            assertTrue(commands.isEmpty())
            assertEquals("sb-${selected.id}", userPreferences.singboxSelectionId)
            assertEquals("SINGBOX", userPreferences.manualEngineId)
        }
    }

    @Test
    fun `missing xray or invalid configuration fails before disconnect`() = runBlocking {
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val commands = mutableListOf<Boolean>()
        var starts = 0
        val handover = KaringHandover(
            linuxPreflight = { owner },
            snapshot = { setOf(owner) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = { error("Unexpected disconnect") },
        )
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val missing = GfVpnV2Runtime({ null }, { error("Unexpected staging") }, "Linux", "amd64")
        val present = GfVpnV2Runtime(
            { ByteArrayInputStream(byteArrayOf(1)) }, { error("Unexpected staging") }, "Linux", "amd64",
        )
        for ((runtime, candidate) in listOf(missing to bean, present to bean.apply { allowInsecure = true })) {
            val result = handover.start(
                consent = true,
                systemVpn = true,
                validateBeforeHandover = {
                    runCatching { validateImportedXhttpPreflight(candidate, runtime) }
                        .exceptionOrNull()?.message
                },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertTrue(result is DesktopEngineStartOutcome.Failed)
        }
        assertEquals(0, starts)
        assertTrue(commands.isEmpty())
    }
}
