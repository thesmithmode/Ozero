package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopSingboxPresetsTest {
    @Test
    fun `bundled presets are the Android asset unchanged`() {
        val android = File("../app/src/main/assets/singbox/preset_groups.json").readText()
        assertEquals(DesktopSingboxPresets.parse(android), DesktopSingboxPresets.groups)
        assertEquals(true, DesktopSingboxPresets.groups.isNotEmpty())
    }

    @Test
    fun `parser drops duplicate URLs and missing keeps user subscriptions untouched`() {
        val presets = DesktopSingboxPresets.parse(
            """{"version":1,"groups":[{"name":"a","url":"https://a.example/s"},""" +
                """{"name":"a2","url":"https://a.example/s"},{"name":"b","url":"https://b.example/s"}]}""",
        )
        assertEquals(
            listOf(
                DesktopSingboxPresetGroup("a", "https://a.example/s"),
                DesktopSingboxPresetGroup("b", "https://b.example/s"),
            ),
            presets,
        )
        val existing = listOf(DesktopSubscriptionGroup(id = "user", name = "Mine", url = " https://a.example/s "))
        assertEquals(
            listOf(DesktopSingboxPresetGroup("b", "https://b.example/s")),
            DesktopSingboxPresets.missing(existing, presets),
        )
        assertEquals(presets, DesktopSingboxPresets.missing(emptyList(), presets))
    }

    @Test
    fun `restore asks for confirmation and re-adds only deleted presets`() = runComposeUiTest {
        val presets = listOf(
            DesktopSingboxPresetGroup("a", "https://a.example/s"),
            DesktopSingboxPresetGroup("b", "https://b.example/s"),
        )
        val added = mutableListOf<Pair<String, String>>()
        var enabled by mutableStateOf(true)
        setContent {
            OzeroDesktopTheme {
                Column {
                    SingboxRestoreDefaults(
                        subscriptions = listOf(
                            DesktopSubscriptionGroup(id = "p", name = "a", url = "https://a.example/s"),
                        ),
                        enabled = enabled,
                        onAddSubscription = { name, url -> added += name to url },
                        presets = presets,
                    )
                }
            }
        }

        onNodeWithText("Восстанавливает удалённые стандартные подписки, не затрагивая добавленные вами")
            .assertIsDisplayed()
        onNodeWithTag("singbox_restore_defaults_button").performClick()
        onNodeWithText("Восстановить подписки").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        assertEquals(emptyList<Pair<String, String>>(), added)

        onNodeWithTag("singbox_restore_defaults_button").performClick()
        onNodeWithText("Удалённые стандартные подписки будут восстановлены. Ваши подписки останутся без изменений.")
            .assertIsDisplayed()
        onNodeWithText("Восстановить подписки").assertIsDisplayed()
        onAllNodesWithText("Восстановить по умолчанию")[1].performClick()
        assertEquals(listOf("b" to "https://b.example/s"), added)
        onNodeWithText("Восстановить подписки").assertDoesNotExist()

        enabled = false
        onNodeWithTag("singbox_restore_defaults_button").assertIsNotEnabled()
    }
}
