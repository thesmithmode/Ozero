package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SingboxImportMenuSizingTest {
    @Test
    fun englishMenuMatchesTheNativeAndroidWidth() = checkMenu("en", 1f, "Add links manually")

    @Test
    fun largerRussianTextExpandsTheMenuAndRemainsActionable() =
        checkMenu("ru", 1.3f, "Добавить ссылки вручную")

    private fun checkMenu(language: String, scale: Float, label: String) =
        runDesktopComposeUiTest(width = 600, height = 720) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    OzeroDesktopTheme(languageTag = language) {
                        SingboxProfileSettingsScreen(
                            modifier = Modifier.fillMaxSize(),
                            importInputs = SingboxImportInputs(null, null, null, null, null),
                            connectionSnapshot = SingboxDesktopConnection.Snapshot(
                                DesktopVpnController.State.STOPPED, false, false, null,
                            ),
                            subscriptionState = SingboxSubscriptionState(),
                            selection = SingboxSubscriptionSelection(automaticSelected = true),
                            onImport = { false }, onSaveSelection = {},
                        )
                    }
                }
            }
            onNodeWithTag("singbox_add_button").performClick()
            val item = onNodeWithText(label).assertIsDisplayed()
            val width = item.getBoundsInRoot().let { it.right - it.left }
            if (language == "en") assertEquals(147.dp, width) else assertTrue(width > 147.dp)
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                it(layouts)
            }
            val text = layouts.single()
            assertEquals(label.length, text.getLineEnd(0, visibleEnd = true))
            assertFalse(text.isLineEllipsized(0))
            item.performClick()
            onNode(isDialog()).assertIsDisplayed()
            onNodeWithText(label).assertIsDisplayed()
        }
}
