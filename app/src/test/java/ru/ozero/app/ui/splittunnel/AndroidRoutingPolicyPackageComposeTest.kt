package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicyPackageComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun invalidPackageKeepsDraftAndCanBeCorrectedBeforeSaving() {
        val group = RoutingGroup(
            "group", "Приложения", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        val requests = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true), emptyList(), true, {},
                    {
                        requests += it
                        config.value = it
                    }, {},
                )
            }
        }
        val groupRow = hasAnyAncestor(hasTestTag("android_routing_group_group"))
        compose.onNode(hasText("Редактировать") and groupRow)
            .performScrollTo().performClick()
        val packages = compose.onNodeWithText("Имена пакетов Android")
        packages.performScrollTo().performTextInput("invalid-package")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithText("Проверьте поля группы.").performScrollTo().assertExists()
        compose.runOnIdle {
            assertEquals(emptyList<RoutingConfig>(), requests)
            assertEquals(group, config.value.groups.single())
        }
        packages.performScrollTo().performTextClearance()
        packages.performTextInput("org.example.app")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, requests.size)
            assertEquals(listOf("org.example.app"), config.value.groups.single().sources.processNames)
            assertEquals(group.sources.domains, config.value.groups.single().sources.domains)
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
    }

    @Test
    fun searchFindsApplicationBeyondCatalogLimitAndSavesSelection() {
        val group = RoutingGroup(
            "group", "Приложения", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        val apps = (1..31).map { InstalledApp("org.example.app$it", "App $it", false) }
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true), apps, true, {},
                    { config.value = it }, {},
                )
            }
        }
        val groupRow = hasAnyAncestor(hasTestTag("android_routing_group_group"))
        compose.onNode(hasText("Редактировать") and groupRow)
            .performScrollTo().performClick()
        compose.onNodeWithText("Ещё 1 — уточните поиск").performScrollTo().assertExists()
        compose.onNodeWithTag("android_routing_package_org.example.app31").assertDoesNotExist()
        compose.onNodeWithText("Поиск приложения").performScrollTo().performTextInput("  APP 31  ")
        val selected = compose.onNodeWithTag("android_routing_package_org.example.app31")
        selected.performScrollTo().assertIsOff().performClick()
        selected.performScrollTo().assertIsOn()
        compose.onNodeWithText("Ещё 1 — уточните поиск").assertDoesNotExist()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("org.example.app31"), config.value.groups.single().sources.processNames)
            assertEquals(group.sources.domains, config.value.groups.single().sources.domains)
        }
    }
}
