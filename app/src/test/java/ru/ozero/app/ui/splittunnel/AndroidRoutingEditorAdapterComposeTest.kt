package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.vpn.routing.AndroidSingboxRoutingAdapter
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingEditorAdapterComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun reorderedAndDisabledGroupsChangeCompiledFirstMatch() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val second = first.copy(id = "second", name = "Вторая", action = RoutingGroupAction.Block)
        val config = mutableStateOf(RoutingConfig(groups = listOf(first, second), privateDirect = false))
        showEditor(config)

        fun domainActions(): List<String> = rules(config.value)
            .filter { it.optJSONArray("domain")?.optString(0) == "example.org" }
            .map { if (it.optString("action") == "reject") "reject" else it.getString("outbound") }

        assertEquals(listOf("direct", "reject"), domainActions())
        compose.onNode(
            hasContentDescription("Повысить приоритет") and
                hasAnyAncestor(hasTestTag("android_routing_group_second")),
        ).performScrollTo().performClick()
        assertEquals(listOf("reject", "direct"), domainActions())
        compose.onNodeWithTag("android_routing_switch_second").performScrollTo().performClick()
        assertEquals(listOf("direct"), domainActions())
        compose.onNodeWithTag("android_routing_switch_first").performScrollTo().performClick()
        assertTrue(domainActions().isEmpty())
    }

    @Test
    fun invalidPortDoesNotChangeCompiledPolicyAndCorrectedMatchAllCombinesConditions() {
        val group = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.com"), ports = listOf(443)),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group), privateDirect = false))
        showEditor(config)
        fun ports() = rules(config.value).mapNotNull { it.optJSONArray("port")?.optInt(0) }
        assertTrue(443 in ports())

        edit("first")
        val port = compose.onNodeWithText("Порты (443 или 1000:2000)")
        port.performScrollTo().performTextClearance()
        port.performTextInput("100001")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithText("Проверьте порт. Допустимы значения от 1 до 65535.")
            .performScrollTo().assertExists()
        assertEquals(group, config.value.groups.single())
        assertTrue(443 in ports())
        assertTrue(8443 !in ports())

        port.performScrollTo().performTextClearance()
        port.performTextInput("8443")
        compose.onNode(hasText("Все типы условий") and hasAnyAncestor(hasTestTag("routing_group_editor")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        val combined = rules(config.value).single { it.optString("type") == "logical" }
        assertEquals("and", combined.getString("mode"))
        val conditions = combined.getJSONArray("rules").objects()
        assertEquals("example.com", conditions.single { it.has("domain") }.getJSONArray("domain").getString(0))
        assertEquals(8443, conditions.single { it.has("port") }.getJSONArray("port").getInt(0))
        assertTrue(443 !in ports())
    }

    @Test
    fun unsupportedEngineIsRejectedUntilDisabledAndRepairedInEditor() {
        val group = RoutingGroup(
            "group", "Настольная", true, RoutingGroupAction.engine("opera"),
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group), privateDirect = false))
        showEditor(config)
        val error = assertFailsWith<IllegalArgumentException> { rules(config.value) }
        assertEquals("Selecting a different routing engine is unavailable on Android", error.message)

        val toggle = compose.onNodeWithTag("android_routing_switch_group")
        toggle.performScrollTo().performClick()
        toggle.assertIsNotEnabled()
        assertTrue(rules(config.value).none { it.optJSONArray("domain")?.optString(0) == "example.org" })
        edit("group")
        compose.onNode(hasText("Текущий движок") and hasAnyAncestor(hasTestTag("routing_group_editor")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        toggle.performScrollTo().performClick()
        val rule = rules(config.value).single { it.optJSONArray("domain")?.optString(0) == "example.org" }
        assertEquals("proxy", rule.getString("outbound"))
    }

    private fun showEditor(config: MutableState<RoutingConfig>) {
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(), editable = true, onBack = {},
                    onChange = { config.value = it }, onReset = {},
                )
            }
        }
    }

    private fun edit(id: String) {
        compose.onNode(
            hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_$id")),
        ).performScrollTo().performClick()
    }

    private fun rules(config: RoutingConfig): List<JSONObject> = runBlocking {
        val input = ConfigBuilder.buildLocalSocksBridgeConfig(
            socksPort = 1081, listenPort = 1080, dnsServers = listOf("https://dns.example/dns-query"),
            ipv6Enabled = true,
        )
        val adapter = AndroidSingboxRoutingAdapter(RuntimeEnvironment.getApplication())
        val result = adapter.apply(input, RoutingConfigCodec.toJson(config), true, true)
        JSONObject(result).getJSONObject("route").getJSONArray("rules").objects()
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
}
