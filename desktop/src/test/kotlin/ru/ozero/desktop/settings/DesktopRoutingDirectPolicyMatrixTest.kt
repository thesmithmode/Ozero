package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class DesktopRoutingDirectPolicyMatrixTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `disabled direct groups can be edited but Windows cannot activate or import direct routes`() {
        val group = RoutingGroup(
            "direct", "Direct", false, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        for (os in listOf("Linux", "Windows 11")) {
            val file = root.resolve(os).resolve("routing.json")
            val store = DesktopRoutingPolicyStore(file)
            store.saveConfig(RoutingConfig(groups = listOf(group)))
            val state = DesktopRoutingEditorState(store, os)
            val before = Files.readString(file)
            val directConfig = state.config.copy(groups = listOf(group.copy(enabled = true)))
            val json = DesktopRoutingConfigJson.toJson(directConfig)
            if (os.startsWith("Windows")) {
                assertThrows<IllegalArgumentException> { state.prepareImport(json) }
                assertFalse(state.setEnabled(group.id, true))
                assertFalse(state.importJson(json))
                assertEquals(before, Files.readString(file))
                assertEquals(listOf(group), state.config.groups)
                assertTrue(state.valid)
            } else {
                assertEquals(directConfig, state.prepareImport(json))
                assertTrue(state.setEnabled(group.id, true))
                assertEquals(directConfig, store.loadConfig(os))
                assertTrue(state.setEnabled(group.id, false))
                assertEquals(listOf(group), store.loadConfig(os).groups)
            }
            assertTrue(state.setFinal(RoutingGroupAction.Block))
            assertNull(state.error)
        }
    }
}
