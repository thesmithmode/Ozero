package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "ru-w480dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegacyRoutingPolicyRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unsupportedSelectorsRequireExplicitRemovalBeforeSaving() {
        val group = RoutingGroup(
            id = "legacy",
            name = "Старая группа",
            enabled = false,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(
                domains = listOf("example.org"),
                processNames = listOf("org.example.app"),
                processPaths = listOf("/usr/bin/example"),
                userIds = listOf(1000),
            ),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        var writes = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state = AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = {
                        writes++
                        config.value = it
                    },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithTag("android_routing_switch_legacy").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_legacy")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Маршрутизация по приложениям требует Android 10 или новее.").performScrollTo()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(0, writes)
            assertEquals(group, config.value.groups.single())
        }
        compose.onNodeWithText("Удалить настольные условия").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(0, writes)
            assertEquals(group, config.value.groups.single())
        }
        compose.onNodeWithText("Удалить имена пакетов").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, writes)
            val saved = config.value.groups.single()
            assertEquals(false, saved.enabled)
            assertEquals(RoutingGroupSources(domains = listOf("example.org")), saved.sources)
        }
    }
}
