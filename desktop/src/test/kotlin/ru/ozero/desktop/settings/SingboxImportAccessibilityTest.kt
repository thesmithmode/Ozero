package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class SingboxImportAccessibilityTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun addMenuHasAccessibleNameAndReturnsKeyboardFocus(largeText: Boolean) =
        runDesktopComposeUiTest(width = if (largeText) 320 else 360, height = if (largeText) 640 else 720) {
            var imports = 0
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, if (largeText) 2f else 1f)) {
                    OzeroDesktopTheme(languageTag = "ru") {
                        SingboxProfileSettingsScreen(
                            modifier = Modifier.fillMaxSize(),
                            importInputs = SingboxImportInputs(null, null, null, null, null),
                            connectionSnapshot = SingboxDesktopConnection.Snapshot(
                                DesktopVpnController.State.STOPPED, false, false, null,
                            ),
                            onImport = {
                                imports++
                                false
                            },
                            onSaveSelection = {},
                        )
                    }
                }
            }
            val add = onNodeWithContentDescription("Добавить")
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            add.performSemanticsAction(SemanticsActions.RequestFocus)
            add.assertIsFocused()
            add.performKeyInput { pressKey(Key.Enter) }
            val options = listOf("Добавить подписку", "Добавить ссылки вручную", "Загрузить из файла")
            options.forEach { onNodeWithText(it).assertIsDisplayed().assertIsEnabled().assertHasClickAction() }

            escapeTopLayer()
            onNode(isPopup()).assertDoesNotExist()
            add.assertIsFocused()
            add.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText(options[0]).performClick()
            onNodeWithText("Новая подписка").assertIsDisplayed()
            escapeTopLayer()
            onNodeWithText("Новая подписка").assertDoesNotExist()
            add.assertIsFocused()

            add.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText(options[1]).performClick()
            onNodeWithText(options[1]).assertIsDisplayed()
            escapeTopLayer()
            onNodeWithText(options[1]).assertDoesNotExist()
            add.assertIsFocused()

            add.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText(options[2]).performClick()
            assertEquals(1, imports)
            add.assertIsFocused()
        }

    private fun ComposeUiTest.escapeTopLayer() {
        val roots = onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().lastIndex].performKeyInput { pressKey(Key.Escape) }
    }
}
