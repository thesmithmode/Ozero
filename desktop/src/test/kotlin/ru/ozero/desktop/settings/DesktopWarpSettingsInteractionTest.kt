package ru.ozero.desktop.settings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.DnsPresets

@OptIn(ExperimentalTestApi::class)
internal class DesktopWarpSettingsInteractionTest : WarpProfileSettingsScreenTestFixture() {
    @Test
    fun `closing WARP information without choosing a link leaves the profile unchanged`() = runComposeUiTest {
        val calls = Calls()
        render(State(listOf(slot("a", "Travel", ipv6 = false)), "a", stopped), calls)
        onNodeWithTag("warp_info_button").performClick()
        onNodeWithText("Закрыть").performClick()
        waitForIdle()
        onNodeWithText("Внешние информационные ресурсы WARP.").assertDoesNotExist()
        assertTrue(calls.openedInfoLinks.isEmpty())
        assertTrue(calls.events.isEmpty())
    }

    @Test
    fun `DNS radio selection replaces manual values and survives registration`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val state = State(listOf(slot("dns", "DNS WARP", ipv6 = false)), "dns", stopped)
        val update = render(state, calls)
        warpProfileAction("DNS WARP", edit = true).performClick()
        onNodeWithTag("warp_edit_dns").performSemanticsAction(SemanticsActions.SetText) { setText ->
            assertTrue(setText(AnnotatedString("192.0.2.53")))
        }
        val tag = "warp_dns_preset_google"
        val preset = DnsPresets.ALL.first { it.id == "google" }
        val expected = preset.servers.joinToString(", ")
        val row = onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertIsNotSelected().assertHasClickAction()
        val semantics = row.fetchSemanticsNode().config
        assertEquals(Role.RadioButton, semantics[SemanticsProperties.Role])
        assertEquals(listOf(AnnotatedString("${preset.name}\n$expected")), semantics[SemanticsProperties.Text])
        onAllNodes(hasAnyAncestor(hasTestTag(tag)) and hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
        row.performMouseInput { click(Offset(24.dp.toPx(), center.y)) }
        row.assertIsSelected()
        update(state.copy(registering = true))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        assertTrue(calls.edits.isEmpty())
        update(state)
        onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(expected, calls.edits.single().dns)
    }
}
