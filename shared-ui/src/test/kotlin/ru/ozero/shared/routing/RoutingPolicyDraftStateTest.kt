package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction

class RoutingPolicyDraftStateTest {
    @Test
    fun `draft survives failed write and closes only after the submitted policy is confirmed`() {
        val group = RoutingGroup(id = "one", name = "One", enabled = false, action = RoutingGroupAction.Auto)
        val original = RoutingConfig(groups = listOf(group))
        val editor = RoutingPolicyDraftState()
        editor.open(group)
        editor.change(requireNotNull(editor.draft).copy(name = "Changed"))
        val submitted = original.copy(groups = listOf(group.copy(name = "Changed")))
        editor.submit(submitted, 4)
        editor.observe(original, saving = false, error = "Save failed", writeAttempt = 4)
        assertNotNull(editor.draft)
        assertNull(editor.feedback)
        editor.observe(original, saving = false, error = "Save failed", writeAttempt = 5)
        assertEquals(RoutingDraftFeedback.Message("Save failed"), editor.feedback)
        assertNotNull(editor.draft)
        editor.submit(submitted, 5)
        editor.observe(submitted, saving = false, error = null, writeAttempt = 6)
        assertNull(editor.draft)
    }

    @Test
    fun `reopening same group retains edits but reopening a changed group resets them`() {
        val group = RoutingGroup(id = "one", name = "One", enabled = false, action = RoutingGroupAction.Auto)
        val editor = RoutingPolicyDraftState()
        editor.open(group)
        editor.change(requireNotNull(editor.draft).copy(name = "Draft"))
        editor.open(group)
        assertEquals("Draft", editor.draft?.name)
        editor.open(group.copy(name = "External"))
        assertEquals("External", editor.draft?.name)
    }

    @Test
    fun matchingExternalConfigDoesNotAcknowledgeAnUnfinishedOrFailedWrite() {
        val group = RoutingGroup(id = "one", name = "One", enabled = false, action = RoutingGroupAction.Auto)
        val pending = RoutingConfig(groups = listOf(group.copy(name = "Updated")))
        val editor = RoutingPolicyDraftState()
        editor.open(group)
        editor.change(requireNotNull(editor.draft).copy(name = "Updated"))
        editor.submit(pending, 4)
        editor.observe(pending, saving = true, error = null, writeAttempt = 5)
        assertNotNull(editor.draft)
        editor.observe(pending, saving = false, error = "Storage error", writeAttempt = 5)
        assertNotNull(editor.draft)
        assertEquals(RoutingDraftFeedback.Message("Storage error"), editor.feedback)
        assertNull(editor.submitted)
    }
}
