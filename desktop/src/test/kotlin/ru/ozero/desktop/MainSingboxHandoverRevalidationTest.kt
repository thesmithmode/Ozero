package ru.ozero.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover

internal class MainSingboxHandoverRevalidationTest : MainDesktopActionFixture() {
    @Test
    fun `removed chain member prevents disconnecting the current VPN until explicitly deselected`() = runBlocking {
        val group = cachedSource("Chain")
        val (selected, wrapper) = group.profiles
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val commands = mutableListOf<Boolean>()
        var starts = 0
        with(desktop) {
            subscriptionGroups = listOf(group)
            profile = SingboxDesktopProfile.parse(selected.profileJson)
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxSelectionId = "sb-${selected.id}",
                singboxChainProfileIds = listOf(wrapper.id),
            )
            val handover = KaringHandover(
                linuxPreflight = {
                    subscriptionGroups = listOf(group.copy(profiles = listOf(selected)))
                    owner
                },
                snapshot = { setOf(owner) },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = { error("Unexpected disconnect wait") },
            )
            val result = handover.start(
                consent = true,
                systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("SINGBOX") },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    true,
                    "Обновите подписку: один из узлов цепочки больше недоступен.",
                ),
                result,
            )
            assertEquals(0, starts)
            assertTrue(commands.isEmpty())
            assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)
            assertEquals(selected.profileJson, profile?.sourceJson)

            userPreferences = userPreferences.copy(singboxChainProfileIds = emptyList())
            assertNull(karingStartupSetupFailure("SINGBOX"))
        }
    }

    @Test
    fun `chain removed after disconnect fails before launch without reconnecting the owner`() = runBlocking {
        val source = cachedSource("Chain")
        val group = source.copy(
            profiles = source.profiles.mapIndexed { index, server ->
                server.copy(
                    profileJson = """
                        {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                         "outbounds":[{"type":"socks","tag":"proxy","server":"node$index.example","server_port":443},
                                      {"type":"direct","tag":"direct"}],
                         "route":{"final":"proxy"}}
                    """.trimIndent(),
                )
            },
        )
        val (selected, wrapper) = group.profiles
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val active = AtomicBoolean(true)
        val events = CopyOnWriteArrayList<String>()
        with(desktop) {
            subscriptionGroups = listOf(group)
            profile = SingboxDesktopProfile.parse(selected.profileJson)
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxSelectionId = "sb-${selected.id}",
                singboxChainProfileIds = listOf(wrapper.id),
            )
            assertNull(karingStartupSetupFailure("SINGBOX"))
            val handover = KaringHandover(
                linuxPreflight = { owner.takeIf { active.get() } },
                snapshot = { if (active.get()) setOf(owner) else emptySet() },
                send = { connect ->
                    events += if (connect) "restore" else "disconnect"
                    active.set(connect)
                    if (!connect) subscriptionGroups = listOf(group.copy(profiles = listOf(selected)))
                    true
                },
                windows = { false },
                pause = {},
            )
            val result = handover.start(
                consent = true,
                systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("SINGBOX") },
            ) {
                events += "retry"
                startIdleDesktopEngine("SINGBOX", true, null).await()
            }
            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    true,
                    "Обновите подписку: один из узлов цепочки больше недоступен.",
                ),
                result,
            )
            assertEquals(listOf("disconnect"), events.toList())
            assertFalse(active.get())
            assertNull(policyRuntime.currentPolicySession)
            assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)
        }
    }
}
