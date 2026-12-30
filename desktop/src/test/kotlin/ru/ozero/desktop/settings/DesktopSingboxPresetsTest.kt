package ru.ozero.desktop.settings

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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.SingboxAdvancedLabels
import ru.ozero.app.ui.settings.engines.SingboxAdvancedScreen
import ru.ozero.app.ui.settings.engines.SingboxAdvancedState
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy

@OptIn(ExperimentalTestApi::class)
class DesktopSingboxPresetsTest {
    @Test
    fun `mirror migration requires provenance and preserves the entire group`() {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val preset = DesktopSingboxPresetGroup("Same", current, "singbox", "one", listOf(old))
        val original = DesktopSubscriptionGroup(
            id = "selected", name = "Edited", url = old, autoUpdate = false, userOrder = 2,
            profiles = listOf(DesktopSubscriptionProfile("pinned", "Node", "{}")),
            builtinPresetKey = "builtin:singbox:one",
        )
        assertEquals(
            listOf(original.copy(url = current)), DesktopSingboxPresets.seedMissing(listOf(original), listOf(preset)),
        )
        val ambiguous = original.copy(builtinPresetKey = null)
        assertEquals(listOf(ambiguous), DesktopSingboxPresets.seedMissing(listOf(ambiguous), listOf(preset)))
        val occupied = DesktopSubscriptionGroup(id = "manual", name = "Same", url = current)
        assertEquals(
            listOf(original, occupied), DesktopSingboxPresets.seedMissing(listOf(original, occupied), listOf(preset)),
        )
        val conflicting = original.copy(id = "other")
        assertEquals(
            listOf(original, conflicting),
            DesktopSingboxPresets.seedMissing(listOf(original, conflicting), listOf(preset)),
        )
        assertEquals(
            "builtin:singbox:one",
            DesktopSingboxPresets.seedMissing(emptyList(), listOf(preset)).single().builtinPresetKey,
        )
    }

    @Test
    fun `parsed mirror aliases preserve ambiguous active group and its profiles`() {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val presets = DesktopSingboxPresets.parse(
            """{"groups":[{"name":"Same","provider":"singbox","id":"one","url":"$current","previousUrls":["$old"]}]}""",
        )
        val active = DesktopSubscriptionGroup(
            id = "old", name = "Same", url = old,
            profiles = listOf(DesktopSubscriptionProfile("node", "Node", "{}")),
        )
        assertEquals(listOf(active), DesktopSingboxPresets.seedMissing(listOf(active), presets))
        val oldHash = requireNotNull(BuiltinSubscriptionPolicy.key(old, listOf(old)))
        assertEquals(
            emptyList<DesktopSubscriptionGroup>(),
            DesktopSingboxPresets.seedMissing(emptyList(), presets, setOf(oldHash)),
        )
    }

    @Test
    fun `legacy deleted marker and stable identity prevent automatic restoration`() {
        val preset = DesktopSingboxPresetGroup("same", "https://public.example/sub", "singbox", "one")
        val old = requireNotNull(BuiltinSubscriptionPolicy.key(preset.url, listOf(preset.url)))
        val manual = DesktopSubscriptionGroup(id = "manual", name = preset.name, url = "https://manual.example/sub")
        assertEquals(listOf(manual), DesktopSingboxPresets.seedMissing(listOf(manual), listOf(preset), setOf(old)))
        assertEquals(
            listOf(manual),
            DesktopSingboxPresets.seedMissing(listOf(manual), listOf(preset), setOf("builtin:singbox:one")),
        )
        assertEquals(
            2, DesktopSingboxPresets.seedMissing(listOf(manual), listOf(preset), setOf("builtin:portal:one")).size,
        )
    }

    @Test
    fun `all bundled legacy markers prevent automatic restoration`() {
        val presets = DesktopSingboxPresets.groups
        val hashes = presets.map { requireNotNull(BuiltinSubscriptionPolicy.key(it.url, listOf(it.url))) }.toSet()
        assertEquals(9, presets.size)
        assertEquals(
            emptyList<DesktopSubscriptionGroup>(), DesktopSingboxPresets.seedMissing(emptyList(), presets, hashes),
        )
    }

    @Test
    fun `catalog changes preserve old sources and cached profiles when adding a new preset`() {
        val old = DesktopSubscriptionGroup(
            id = "old", name = "Edited", url = "https://old.example/sub", autoUpdate = false,
            userOrder = 0, serverCount = 1,
            profiles = listOf(DesktopSubscriptionProfile("node", "Node", "{}")),
        )
        val custom = DesktopSubscriptionGroup(
            id = "custom", name = "New", url = "https://custom.example/sub", userOrder = 1,
        )
        val preset = DesktopSingboxPresetGroup("New", "https://new.example/sub")

        val seeded = DesktopSingboxPresets.seedMissing(listOf(old, custom), listOf(preset))

        assertEquals(listOf(old, custom), seeded.take(2))
        assertEquals(preset.url, seeded.last().url)
        assertEquals(2, seeded.last().userOrder)
    }

    @Test
    fun `manual restore matches normalized URLs and does not duplicate presets`() {
        val presets = listOf(
            DesktopSingboxPresetGroup("a", " https://a.example/sub "),
            DesktopSingboxPresetGroup("duplicate", "https://a.example/sub"),
            DesktopSingboxPresetGroup("b", "https://b.example/sub"),
        )
        val existing = listOf(DesktopSubscriptionGroup(id = "a", name = "a", url = "https://a.example/sub"))
        assertEquals(listOf(presets.last()), DesktopSingboxPresets.missing(existing, presets))
        assertEquals(listOf(presets.first(), presets.last()), DesktopSingboxPresets.missing(emptyList(), presets))
    }

    @Test
    fun `new preset is seeded while a previously added preset remains deleted`() {
        val presets = listOf(
            DesktopSingboxPresetGroup("old", "https://old.example/sub"),
            DesktopSingboxPresetGroup("new", "https://new.example/sub"),
        )
        val oldKey = requireNotNull(BuiltinSubscriptionPolicy.key(presets.first().url, presets.map { it.url }))
        val seeded = DesktopSingboxPresets.seedMissing(emptyList(), presets, setOf(oldKey))
        assertEquals(listOf(presets.last().url), seeded.map { it.url })
        assertEquals(presets, DesktopSingboxPresets.missing(emptyList(), presets))
    }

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
                val existing = listOf(DesktopSubscriptionGroup(id = "p", name = "a", url = "https://a.example/s"))
                SingboxAdvancedScreen(
                    state = SingboxAdvancedState(false, "cf", emptyList(), 3, enabled, false, false),
                    labels = SingboxAdvancedLabels(
                        title = desktopString("singbox_advanced_title"), sort = desktopString("singbox_sort_section"),
                        latency = desktopString("singbox_sort_by_latency"),
                        name = desktopString("singbox_sort_by_name"),
                        dns = desktopString("singbox_dns_section"), dnsSummary = desktopString("singbox_dns_summary"),
                        timeout = desktopString("singbox_probe_timeout_label"),
                        timeoutValue = { desktopString("singbox_probe_timeout_value", it) },
                        timeoutHint = desktopString("singbox_probe_timeout_hint"),
                        actions = desktopString("singbox_actions_section"),
                        ping = desktopString("singbox_ping_all_button"),
                        refresh = desktopString("singbox_refresh_all_button"),
                        subscriptions = desktopString("singbox_subscriptions_section"),
                        restoreHint = desktopString("singbox_restore_defaults_hint"),
                        restore = desktopString("singbox_restore_defaults_button"),
                        restoreTitle = desktopString("singbox_restore_defaults_title"),
                        restoreConfirm = desktopString("singbox_restore_defaults_confirm"),
                        cancel = desktopString("singbox_cancel"),
                    ),
                    onBack = {}, onSort = {}, onDns = {}, onTimeout = {}, onPing = {}, onRefresh = {},
                    onRestore = {
                        DesktopSingboxPresets.missing(existing, presets).forEach { added += it.name to it.url }
                    },
                )
            }
        }

        onNodeWithTag("singbox_restore_defaults_button").performScrollTo()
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
