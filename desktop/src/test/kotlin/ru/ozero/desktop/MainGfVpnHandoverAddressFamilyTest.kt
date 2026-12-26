package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover

internal class MainGfVpnHandoverAddressFamilyTest : MainDesktopActionFixture() {
    override fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(
        store = store,
        runtime = {
            GfVpnV2Runtime(
                resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                createWorkspace = { error("preflight must not create a workspace") },
                osName = "Linux",
                architecture = "amd64",
            )
        },
        resolveIpv4 = { error("preflight must not resolve endpoints") },
        resolveDual = { error("preflight must not resolve endpoints") },
    )

    @Test
    fun `incompatible manual endpoints cannot disconnect Karing and compatible choices pass`() = runBlocking {
        fun key(byte: Byte) = URLEncoder.encode(
            Base64.getEncoder().encodeToString(ByteArray(32) { byte }), StandardCharsets.UTF_8,
        )
        val v6 = "trojan://fixture@[2001:db8::1]:443#IPv6"
        val wg = "wg://wg.example:2408?pk=${key(1)}&peer_pk=${key(2)}&address=" +
            URLEncoder.encode("2001:db8::2/128", StandardCharsets.UTF_8)
        val v4 = "trojan://fixture@192.0.2.1:443#IPv4"
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val active = AtomicBoolean(true)
        val commands = mutableListOf<Boolean>()
        var starts = 0
        with(desktop) {
            val handover = KaringHandover(
                linuxPreflight = { owner.takeIf { active.get() } },
                snapshot = { if (active.get()) setOf(owner) else emptySet() },
                send = { connect ->
                    commands += connect
                    active.set(connect)
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            userPreferences = userPreferences.copy(ipv6Enabled = false)
            for (link in listOf(v6, wg)) {
                gfVpnSettings = GfVpnV2Settings(
                    manualLinks = listOf(v6, wg, v4).joinToString("\n"),
                    selection = GfVpnShareLinks.parse(link).key,
                )
                val result = handover.start(
                    consent = true,
                    systemVpn = true,
                    validateBeforeHandover = { karingStartupSetupFailure("GFVPN") },
                ) {
                    starts++
                    DesktopEngineStartOutcome.Started
                }
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, "Нет серверов gfVPN для выбранного режима IP."),
                    result,
                )
                assertTrue(commands.isEmpty())
                assertTrue(active.get())
                assertEquals(0, starts)
                assertThrows(IllegalStateException::class.java) {
                    configuredProxyTargetFactories(setOf(GFVPN_ENGINE_ID), emptySet(), false)
                }
                userPreferences = userPreferences.copy(ipv6Enabled = true)
                assertNull(karingStartupSetupFailure("GFVPN"))
                userPreferences = userPreferences.copy(ipv6Enabled = false)
                assertEquals(1, configuredProxyTargetFactories(setOf(GFVPN_ENGINE_ID), emptySet(), true).size)
            }
            gfVpnSettings = gfVpnSettings.copy(selection = GfVpnShareLinks.parse(v4).key)
            assertNull(karingStartupSetupFailure("GFVPN"))
            val result = handover.start(
                consent = true,
                systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("GFVPN") },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertEquals(DesktopEngineStartOutcome.Started, result)
            assertEquals(listOf(false), commands)
            assertEquals(1, starts)
        }
    }
}
