package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingRegionSelection

class DesktopRoutingEditorStateTest {
    @TempDir
    lateinit var root: Path

    private val file get() = root.resolve("ozero").resolve("routing-policy.json")
    private fun store() = DesktopRoutingPolicyStore(file)

    private val telegram = RoutingGroup(
        "tg", "Telegram", true, RoutingGroupAction.Auto, RoutingGroupSources(domainSuffixes = listOf("telegram.org")),
    )

    @Test
    fun `a full imported list cannot create another draft and frees exactly one slot when a group is removed`() {
        val groups = (1..RoutingModelRules.MAX_GROUPS).map { telegram.copy(id = "g-$it") }
        store().saveConfig(RoutingConfig(groups = groups))
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertFalse(state.canAddGroup)
        assertNull(state.newDraft())
        assertEquals(groups, store().loadConfig().groups)
        assertTrue(state.remove(groups.last().id))
        assertTrue(state.canAddGroup)
        assertNotNull(state.newDraft())
        assertEquals(RoutingModelRules.MAX_GROUPS - 1, state.config.groups.size)
    }

    @Test
    fun `a failed first save of a new group leaves the original list retryable`() {
        store().saveConfig(RoutingConfig())
        val state = DesktopRoutingEditorState(store(), "Linux")
        val original = Files.readAllBytes(file)
        Files.delete(file)
        Files.createDirectory(file)
        assertFalse(state.insert(telegram))
        assertTrue(state.config.groups.isEmpty())
        assertFalse(state.valid)
        assertNull(state.add())
        Files.delete(file)
        Files.write(file, original)
        assertTrue(state.insert(telegram))
        assertEquals(listOf(telegram), store().loadConfig().groups)
        assertTrue(state.valid)
    }

    @Test
    fun `failed regional probe group save blocks use until the exact policy is persisted`() {
        val original = RoutingRegionSelection.select(RoutingConfig(), "RU", true)
        store().saveConfig(original)
        val state = DesktopRoutingEditorState(store(), "Linux")
        val optedIn = checkNotNull(DesktopRegionProbeRules.change(state.config, true))
        val bytes = Files.readAllBytes(file)
        Files.delete(file)
        Files.createDirectory(file)
        assertFalse(state.applyImport(optedIn))
        assertFalse(state.valid)
        assertEquals(DesktopRoutingEditorState.SAVE_FAILED, state.error)
        Files.delete(file)
        Files.write(file, bytes)
        assertEquals(original, store().loadConfig())
        assertTrue(state.applyImport(optedIn))
        assertTrue(state.valid)
        assertEquals(optedIn, store().loadConfig())
    }

    @Test
    fun `blank routing diagnostics use the specific action fallback`() {
        for (fallback in listOf(DesktopRoutingEditorState.INVALID_CHANGE, DesktopRoutingEditorState.SAVE_FAILED)) {
            for (detail in listOf(null, "", "  ")) {
                assertEquals(fallback, routingFailureMessage(IllegalStateException(detail), fallback))
            }
            assertEquals(fallback, routingFailureMessage(IllegalArgumentException("invalid host"), fallback))
        }
    }

    @Test
    fun `missing file shows the platform default and nothing is written until an edit`() {
        val linux = DesktopRoutingEditorState(store(), "Linux")
        assertEquals(RoutingPresets.russia(), linux.config)
        assertTrue(linux.valid)
        assertTrue(linux.directAllowed)
        assertFalse(Files.exists(file))
        val windows = DesktopRoutingEditorState(store(), "Windows 11")
        assertEquals(RoutingPresets.fullTunnel(), windows.config)
        assertFalse(windows.directAllowed)
    }

    @Test
    fun `unreadable file keeps the editor invalid and untouched until the first successful save`() {
        Files.createDirectories(file.parent)
        Files.writeString(file, "{")
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertFalse(state.valid)
        assertEquals(DesktopRoutingEditorState.LOAD_FAILED, state.error)
        assertEquals("{", Files.readString(file))
        assertTrue(state.setFinal(RoutingGroupAction.Block))
        assertTrue(state.valid)
        assertNull(state.error)
        assertEquals(RoutingGroupAction.Block, store().loadConfig().finalAction)
    }

    @Test
    fun `group operations persist in order`() {
        store().saveConfig(RoutingConfig(groups = listOf(telegram), finalAction = RoutingGroupAction.Direct))
        val state = DesktopRoutingEditorState(store(), "Linux")
        val added = checkNotNull(state.add())
        assertEquals(listOf("tg", added.id), store().loadConfig().groups.map { it.id })
        assertTrue(state.move(added.id, -1))
        assertEquals(listOf(added.id, "tg"), store().loadConfig().groups.map { it.id })
        assertTrue(state.setEnabled("tg", false))
        assertFalse(store().loadConfig().groups.last().enabled)
        assertTrue(
            state.update(
                added.copy(
                    name = "Работа",
                    enabled = true,
                    sources = RoutingGroupSources(domains = listOf("corp.example")),
                ),
            ),
        )
        assertEquals("Работа", store().loadConfig().groups.first().name)
        assertTrue(state.remove(added.id))
        assertEquals(listOf("tg"), store().loadConfig().groups.map { it.id })
        assertTrue(state.setPrivateDirect(false))
        assertFalse(store().loadConfig().privateDirect)
        assertTrue(state.applyFullTunnelPreset())
        assertEquals(RoutingPresets.fullTunnel(), store().loadConfig())
        assertTrue(state.applyRussiaPreset())
        assertEquals(RoutingPresets.russia(), store().loadConfig())
    }

    @Test
    fun `encrypted DNS survives preset changes and import export`() {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.setDnsProvider(DnsProvider.CLOUDFLARE))
        assertEquals(DnsProvider.CLOUDFLARE, store().loadConfig().dnsProvider)
        assertTrue(state.applyFullTunnelPreset())
        assertEquals(DnsProvider.CLOUDFLARE, state.config.dnsProvider)
        assertTrue(state.applyRussiaPreset())
        assertEquals(DnsProvider.CLOUDFLARE, state.config.dnsProvider)
        val exported = state.exportJson()
        assertTrue(state.setDnsProvider(DnsProvider.GOOGLE))
        assertTrue(state.importJson(exported))
        assertEquals(DnsProvider.CLOUDFLARE, state.config.dnsProvider)
        assertEquals(state.config, store().loadConfig())
    }

    @Test
    fun `an empty group cannot be enabled and invalid groups are rejected without touching memory`() {
        val state = DesktopRoutingEditorState(store(), "Linux")
        val added = state.add()!!
        val before = state.config
        assertFalse(state.setEnabled(added.id, true))
        assertEquals(DesktopRoutingEditorState.EMPTY_GROUP_MESSAGE, state.error)
        assertEquals(before, state.config)
        assertFalse(
            state.update(added.copy(enabled = true, sources = RoutingGroupSources(domains = listOf("Upper.example")))),
        )
        assertEquals("Домены должны быть в каноническом формате.", state.error)
        assertEquals(before, state.config)
        assertFalse(
            state.update(
                added.copy(enabled = true, sources = RoutingGroupSources(domains = listOf("Not Canonical.example"))),
            ),
        )
        assertEquals("Проверьте доменное имя.", state.error)
        assertEquals(before, state.config)
        assertFalse(state.update(added.copy(id = "unknown")))
        assertEquals(before, state.config)
        assertTrue(state.valid)
    }

    @Test
    fun `windows rejects every direct route because the kill switch stays on`() {
        val state = DesktopRoutingEditorState(store(), "Windows 10")
        assertFalse(state.setFinal(RoutingGroupAction.Direct))
        assertEquals(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE, state.error)
        assertFalse(state.applyRussiaPreset())
        assertEquals(RoutingPresets.fullTunnel(), state.config)
        assertTrue(state.setFinal(RoutingGroupAction.engine("warp")))
        assertNull(state.error)
    }

    @Test
    fun `a failed write stays on screen, blocks connecting and is saved by the next successful change`() {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.setFinal(RoutingGroupAction.Auto))
        Files.delete(file)
        Files.createDirectory(file)
        assertFalse(state.setFinal(RoutingGroupAction.Block))
        assertFalse(state.valid)
        assertEquals(DesktopRoutingEditorState.SAVE_FAILED, state.error)
        assertEquals(RoutingGroupAction.Block, state.config.finalAction)
        Files.delete(file)
        assertTrue(state.setPrivateDirect(false))
        assertTrue(state.valid)
        val saved = store().loadConfig()
        assertEquals(RoutingGroupAction.Block, saved.finalAction)
        assertFalse(saved.privateDirect)
    }

    @Test
    fun `import accepts v2 and v3 JSON, export round-trips, invalid import keeps the file`() {
        val state = DesktopRoutingEditorState(store(), "Linux")
        val v3 =
            RoutingConfig(groups = listOf(telegram), finalAction = RoutingGroupAction.Direct, privateDirect = false)
        assertTrue(state.importJson(DesktopRoutingConfigJson.toJson(v3)))
        assertEquals(v3, store().loadConfig())
        assertEquals(DesktopRoutingConfigJson.toJson(v3), state.exportJson())
        val bytes = Files.readAllBytes(file)
        assertFalse(state.importJson("{invalid"))
        assertEquals("Некорректный JSON. Проверьте синтаксис и повторите импорт.", state.error)
        assertArrayEquals(bytes, Files.readAllBytes(file))
        assertTrue(state.importJson(DesktopRoutingPolicyJsonFixtures.V2_ENGINE_DEFAULT))
        assertEquals(RoutingGroupAction.Auto, store().loadConfig().finalAction)
        state.showMessage("готово")
        assertEquals("готово", state.error)
    }
}

internal object DesktopRoutingPolicyJsonFixtures {
    val V2_ENGINE_DEFAULT: String = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson.toJson(
        DesktopRoutingPolicyStore.defaultPolicy(),
    )
}
