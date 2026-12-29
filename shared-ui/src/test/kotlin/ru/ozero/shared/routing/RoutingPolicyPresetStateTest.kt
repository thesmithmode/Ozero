package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

class RoutingPolicyPresetStateTest {
    @Test
    fun `desktop preset rejects changed policy and keeps dialog open`() {
        val original = RoutingConfig()
        val state = RoutingPolicyPresetState()
        state.request(russia = true, config = original)
        assertFalse(state.confirm(original.copy(finalAction = RoutingGroupAction.Block), true, "Changed") { null })
        assertEquals("Changed", state.error)
        assertTrue(state.pending?.russia == true)
    }

    @Test
    fun `failed preset retains error and successful retry closes dialog`() {
        val original = RoutingConfig()
        val state = RoutingPolicyPresetState()
        state.request(russia = false, config = original)
        assertFalse(state.confirm(original, true, "Changed") { "Save failed" })
        assertEquals("Save failed", state.error)
        assertTrue(state.confirm(original, true, "Changed") { null })
        assertNull(state.pending)
        assertNull(state.error)
    }

    @Test
    fun `android applies preset after an external policy change`() {
        val state = RoutingPolicyPresetState()
        val original = RoutingConfig()
        state.request(russia = true, config = original)
        var selected: Boolean? = null
        assertTrue(
            state.confirm(original.copy(finalAction = RoutingGroupAction.Block), false, "") {
                selected = it
                null
            },
        )
        assertEquals(true, selected)
        assertNull(state.pending)
    }
}
