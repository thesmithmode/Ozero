package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicyRepairComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(sdk = [28])
    fun oldAndroidCanRepairUnsupportedPackageAndDesktopSelectors() {
        val group = RoutingGroup(
            "legacy", "Старые правила", true, RoutingGroupAction.Auto,
            RoutingGroupSources(
                domains = listOf("example.org"),
                processNames = listOf("org.example.app"),
                processPaths = listOf("/usr/bin/app"),
                userIds = listOf(1000),
            ),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val row = hasAnyAncestor(hasTestTag("android_routing_group_legacy"))
        compose.onNode(hasText("Редактировать") and row).performScrollTo().performClick()
        compose.onNodeWithText("Маршрутизация по приложениям требует Android 10 или новее.")
            .performScrollTo().assertExists()
        compose.onNodeWithText("Удалить имена пакетов").performScrollTo().performClick()
        compose.onNodeWithText("Удалить имена пакетов").assertDoesNotExist()
        compose.onNodeWithText("Удалить настольные условия").performScrollTo().performClick()
        compose.onNodeWithText("Удалить настольные условия").assertDoesNotExist()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            val saved = config.value.groups.single().sources
            assertEquals(listOf("example.org"), saved.domains)
            assertTrue(saved.processNames.isEmpty())
            assertTrue(saved.processPaths.isEmpty())
            assertTrue(saved.userIds.isEmpty())
        }
    }

    @Test
    fun uidOnlyDesktopSelectorCanBeRemovedOnAndroid() {
        val group = RoutingGroup(
            "uid", "По UID", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org"), userIds = listOf(1000)),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_uid")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Удалить настольные условия").performScrollTo().performClick()
        compose.onNodeWithText("Удалить настольные условия").assertDoesNotExist()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(config.value.groups.single().sources.userIds.isEmpty())
            assertEquals(listOf("example.org"), config.value.groups.single().sources.domains)
        }
    }

    @Test
    fun unchangedSaveAndIdenticalImportCloseDraftWithoutWriting() {
        val group = RoutingGroup(
            "group", "Работа", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = RoutingConfig(groups = listOf(group))
        var writes = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { writes++ },
                    onReset = {},
                )
            }
        }
        val edit = hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group"))
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Несохранённая")
        compose.onNodeWithText("Импорт").performScrollTo().performClick()
        compose.onNodeWithText("Вставьте JSON правил").performScrollTo()
            .performTextInput(RoutingConfigCodec.toJson(config))
        compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, writes) }
    }

    @Test
    fun emptyDisabledGroupRequiresSourceBeforeItCanBeEnabled() {
        val group = RoutingGroup("group", "Пустая", false, RoutingGroupAction.Auto, RoutingGroupSources())
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val toggle = compose.onNodeWithTag("android_routing_switch_group")
        toggle.performScrollTo().assertIsOff().assertIsNotEnabled()
        val edit = hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group"))
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNodeWithText("Домены (точное совпадение)").performScrollTo().performTextInput("example.org")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        toggle.performScrollTo().assertIsOff().assertIsEnabled().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(listOf("example.org"), config.value.groups.single().sources.domains) }
    }
}
