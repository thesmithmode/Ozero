package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets

class DesktopRoutingConfigStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `missing file yields the platform default`() {
        val store = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
        assertEquals(DesktopRoutingPolicyStore.defaultConfig(), store.loadConfig())
        assertEquals(RoutingPresets.russia(), DesktopRoutingPolicyStore.defaultConfig("Linux"))
        assertEquals(RoutingPresets.fullTunnel(), DesktopRoutingPolicyStore.defaultConfig("Windows 11"))
    }

    @Test
    fun `v3 save and load round-trip and v2 files migrate`() {
        val file = directory.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        store.save(
            DesktopRoutingPolicy(
                DesktopRoutingAction.DIRECT,
                listOf(
                    DesktopRoutingRule(
                        id = "r",
                        priority = 1,
                        enabled = true,
                        domains = listOf("a.ru"),
                        action = DesktopRoutingAction.BLOCK,
                    ),
                ),
            ),
        )
        val migrated = store.loadConfig()
        assertEquals(RoutingGroupAction.Direct, migrated.finalAction)
        assertEquals(listOf("r"), migrated.groups.map { it.id })
        val edited = migrated.copy(
            groups =
            migrated.groups +
                RoutingGroup(
                    "tg",
                    "Telegram",
                    true,
                    RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
                ),
            privateDirect = true,
        )
        store.saveConfig(edited)
        assertEquals(edited, store.loadConfig())
        assertEquals(true, Files.readString(file).contains("\"version\": 3"))
    }

    @Test
    fun `invalid content is reported as IOException`() {
        val file = directory.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        Files.writeString(file, """{"version":3}""")
        assertThrows(IOException::class.java) { store.loadConfig() }
        Files.write(file, byteArrayOf(0xC3.toByte(), 0x28))
        assertThrows(IOException::class.java) { store.loadConfig() }
        val bad = RoutingPresets.russia().let {
            it.copy(groups = it.groups.map { g -> g.copy(sources = g.sources.copy(domains = listOf("UPPER"))) })
        }
        assertThrows(IOException::class.java) { store.saveConfig(bad) }
    }
}
