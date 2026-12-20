package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class DesktopRoutingRecoveryRoundTripTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `ordered rules survive reload and rejected imports leave the saved policy intact`() {
        val file = root.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        val state = DesktopRoutingEditorState(store, "Linux")
        assertTrue(state.applyFullTunnelPreset())
        val first = state.add()!!
        val second = state.add()!!
        assertTrue(
            state.update(
                first.copy(
                    name = "First",
                    enabled = true,
                    action = RoutingGroupAction.Block,
                    sources = RoutingGroupSources(domains = listOf("first.example")),
                ),
            ),
        )
        assertTrue(
            state.update(
                second.copy(
                    name = "Second",
                    enabled = true,
                    action = RoutingGroupAction.Auto,
                    sources = RoutingGroupSources(domains = listOf("second.example")),
                ),
            ),
        )
        assertTrue(state.move(second.id, -1))
        val expected = state.config
        val bytes = Files.readAllBytes(file)
        assertFalse(state.importJson("{"))
        assertEquals(expected, state.config)
        assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
        assertEquals(expected, DesktopRoutingEditorState(store, "Linux").config)
        assertTrue(state.remove(first.id))
        assertEquals(state.config, store.loadConfig("Linux"))
        assertNull(state.error)
    }

    @Test
    fun `unreadable policy blocks use until a valid replacement is saved`() {
        val file = root.resolve("routing.json")
        Files.writeString(file, "{broken")
        val store = DesktopRoutingPolicyStore(file)
        val state = DesktopRoutingEditorState(store, "Linux")
        assertFalse(state.valid)
        assertEquals(DesktopRoutingEditorState.LOAD_FAILED, state.error)
        assertFalse(state.importJson("{"))
        assertFalse(state.valid)
        assertEquals("{broken", Files.readString(file))
        assertTrue(state.applyFullTunnelPreset())
        assertTrue(state.valid)
        assertNull(state.error)
        assertEquals(state.config, DesktopRoutingEditorState(store, "Linux").config)
    }

    @Test
    fun `Windows rejects enabling a disabled direct rule without changing the saved policy`() {
        val file = root.resolve("routing.json")
        val store = DesktopRoutingPolicyStore(file)
        val state = DesktopRoutingEditorState(store, "Windows 11")
        val group = state.add()!!
        assertTrue(
            state.update(
                group.copy(
                    action = RoutingGroupAction.Direct,
                    sources = RoutingGroupSources(domains = listOf("direct.example")),
                ),
            ),
        )
        val expected = state.config
        val bytes = Files.readAllBytes(file)
        assertFalse(state.setEnabled(group.id, true))
        assertEquals(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE, state.error)
        assertEquals(expected, state.config)
        assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
        assertEquals(expected, store.loadConfig("Windows 11"))
    }
}
