package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class SingboxProfileSummaryScreenTest {
    @TempDir
    lateinit var exportDir: Path

    @Test
    fun `open export confirmation follows the selected language`() = runComposeUiTest {
        val profile = SingboxDesktopProfile.parse(profileJson("identity.example"))
        var language by mutableStateOf("ru")
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                SingboxProfileSummary(profile = profile, selectionSaved = true, onSaveSelection = {})
            }
        }
        onNodeWithText("⋮").assertDoesNotExist()
        onNodeWithTag("desktop-singbox-profile-actions").assertIsDisplayed()
        onNodeWithTag("desktop-singbox-profile-actions").performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        onNodeWithText("Экспортировать профиль sing-box?").assertExists()
        for (tag in listOf("en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja", "ru")) {
            runOnIdle { language = tag }
            onNodeWithText(DesktopStrings.get("desktop_singbox_export_warning", tag)).assertExists()
            onNodeWithText(DesktopStrings.get("desktop_singbox_choose_file", tag)).assertExists()
        }
    }

    @Test
    fun `profile selection can be saved and reflects saved state`() = runComposeUiTest {
        val profile = SingboxDesktopProfile.parse(profileJson("identity.example"))
        var saved by mutableStateOf(false)
        var saves = 0
        setContent {
            Box(Modifier.size(900.dp, 1400.dp)) {
                OzeroDesktopTheme {
                    SingboxProfileSummary(
                        profile = profile,
                        selectionSaved = saved,
                        onSaveSelection = { saves++ },
                    )
                }
            }
        }
        onNodeWithText("Сохранить выбранный профиль").assertIsEnabled().performClick()
        assertEquals(1, saves)
        runOnIdle { saved = true }
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
    }

    @Test
    fun `replacing the visible profile drops the old export consent and result`() = runComposeUiTest {
        val a = SingboxDesktopProfile.parse(profileJson("first.example"))
        val b = SingboxDesktopProfile.parse(profileJson("second.example"))
        var visible by mutableStateOf(a)
        var dialogs = 0
        val path = exportDir.resolve("selected.json")
        setContent {
            OzeroDesktopTheme {
                SingboxProfileSummary(
                    profile = visible,
                    selectionSaved = true,
                    onSaveSelection = {},
                    chooseExportFile = {
                        dialogs++
                        path.toFile()
                    },
                )
            }
        }
        onNodeWithTag("desktop-singbox-profile-actions").performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        onNodeWithText("Выбрать файл").assertExists()
        runOnIdle { visible = b }
        onNodeWithText("Выбрать файл").assertDoesNotExist()
        assertEquals(0, dialogs)
        assertTrue(Files.notExists(path))
        onNodeWithTag("desktop-singbox-profile-actions").performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        onNodeWithText("Выбрать файл").performClick()
        onNodeWithText("JSON-профиль экспортирован.").assertExists()
        assertEquals(b.sourceJson, Files.readString(path))
        runOnIdle { visible = a }
        onNodeWithText("JSON-профиль экспортирован.").assertDoesNotExist()
        assertEquals(1, dialogs)
    }

    @Test
    fun `profile export handles cancellation unavailable destination and recovery`() = runComposeUiTest {
        val json = profileJsonWithServers((1..7).map { "server-$it.example" })
        val profile = SingboxDesktopProfile.parse(json)
        var destination: File? = null
        setContent {
            Box(Modifier.size(900.dp, 1400.dp)) {
                OzeroDesktopTheme {
                    SingboxProfileSummary(
                        profile = profile,
                        selectionSaved = true,
                        onSaveSelection = {},
                        chooseExportFile = { destination },
                    )
                }
            }
        }
        onNodeWithText("И ещё 2").assertDoesNotExist()
        fun export() {
            onNodeWithTag("desktop-singbox-profile-actions").performClick()
            onNodeWithText("Экспортировать JSON-профиль").performClick()
            onNodeWithText("Выбрать файл").performClick()
            waitForIdle()
        }
        export()
        onNodeWithText("JSON-профиль экспортирован.").assertDoesNotExist()
        destination = exportDir.resolve("missing/profile").toFile()
        export()
        onNodeWithText("Не удалось экспортировать профиль.", substring = true).assertExists()
        destination = exportDir.resolve("profile").toFile()
        export()
        onNodeWithText("JSON-профиль экспортирован.").assertExists()
        onNodeWithText("Не удалось экспортировать профиль.", substring = true).assertDoesNotExist()
        assertEquals(json, Files.readString(exportDir.resolve("profile.json")))
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxProfileSettingsScreenTest {
    @Test
    fun `opening empty group during another refresh loads it once after refresh completes`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val groups = listOf(group("other", "Other", 0), group("empty", "Empty", 1))
        val initial = Model(snapshot = stopped, subscriptions = groups, refreshing = "other")
        val update = render(initial, events)

        toggleSingboxGroup("empty")
        assertTrue(events.isEmpty())
        update(initial.copy(refreshing = null))
        assertEquals(listOf("refresh:empty"), events)

        update(initial.copy(refreshing = "empty"))
        update(initial.copy(refreshing = null))
        waitForIdle()
        assertEquals(listOf("refresh:empty"), events)
    }

    @Test
    fun `automatic selection does not claim cached servers are available`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial =
            Model(snapshot = stopped, automaticSelected = true, subscriptions = listOf(group("one", "One", 0)))
        val update = render(initial, events)

        onNodeWithTag("singbox_auto_mode_item").assertIsSelected()
        onAllNodesWithText("Доступные серверы:", substring = true).assertCountEquals(0)
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
        onNodeWithText("Нет доступных маршрутов. Проверьте подписки и цепочку.").assertDoesNotExist()
        onNodeWithTag("singbox_advanced_back").performClick()

        update(initial.copy(automaticUnavailable = true))
        onNodeWithTag("singbox_auto_mode_item").assertIsSelected()
        openStatus()
        onNodeWithText("Нет доступных маршрутов. Проверьте подписки и цепочку.").assertExists()
        closeStatus()
        onAllNodesWithText("Доступные серверы:", substring = true).assertCountEquals(0)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `automatic row follows groups and settings opens directly`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val empty = Model(snapshot = stopped, automaticSelected = true, pinned = "missing")
        val update = render(empty, events, width = 360)
        onNodeWithTag("singbox_auto_mode_item").assertDoesNotExist()
        onNodeWithTag("singbox_auto_divider").assertDoesNotExist()
        onNodeWithTag("singbox_more_button").assertDoesNotExist()
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        update(empty.copy(subscriptions = listOf(group("one", "One", 0))))
        onNodeWithTag("singbox_auto_mode_item").assertIsDisplayed()
        onNodeWithTag("singbox_auto_divider").assertExists()
    }

    @Test
    fun `maximum subscription catalog composes only visible rows`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val raw = profileJson("cached.example")
        val groups = (0 until DesktopSubscriptionStore.MAX_GROUPS).map { groupIndex ->
            group(
                "g$groupIndex", "Source $groupIndex", groupIndex,
                profiles =
                (0 until DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP).map { node ->
                    DesktopSubscriptionProfile("p$groupIndex-$node", "Node $groupIndex/$node", raw)
                }
            )
        }
        render(Model(snapshot = stopped, subscriptions = groups), events, width = 740)
        toggleSingboxGroup(groups.first().id)
        val rows = SemanticsMatcher("subscription profile rows") {
            it.config.getOrNull(SemanticsProperties.TestTag)
                ?.startsWith(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX) == true
        }
        assertTrue(onAllNodes(rows).fetchSemanticsNodes().size < 50)
        val groupId = groups.last().id
        val last = groups.last().profiles.last()
        val tag = DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + groupId + ":" + last.id
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("auto-selection")
        onNodeWithTag(tag).assertDoesNotExist()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$groupId")
        toggleSingboxGroup(groupId)
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:$groupId:" + last.id)
        onNodeWithTag(tag).assertIsDisplayed().performClick()
        assertEquals(listOf("select:" + last.id), events)
        assertTrue(onAllNodes(rows).fetchSemanticsNodes().size < 50)
    }

    @Test
    fun `incomplete profile identity and other sessions never enable saving or importing`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profile = SingboxDesktopProfile.parse(profileJson("identity.example"))
        val initial = Model(profile = profile, savedProfileId = "previous", snapshot = stopped)
        val update = render(initial, events)

        openLocalProfile()
        singboxText("Ранее выбранный профиль sing-box недоступен.", substring = true).assertExists()
        onNodeWithText("Сохранить выбранный профиль").assertDoesNotExist()
        update(initial.copy(profileId = "current", anotherSession = true, advanced = true))
        singboxText("Сохранить выбранный профиль").assertIsNotEnabled()
        closeLocalProfile()
        onNodeWithTag("singbox_add_button").assertIsNotEnabled()
        update(initial.copy(profileId = "current", savedProfileId = "current"))
        openLocalProfile()
        singboxText("Выбор сохранён").assertExists()
        closeLocalProfile()
        openAddMenu()
        onNodeWithText("Загрузить из файла").assertIsEnabled()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `only the opened group shows profiles and errors and removal clears its expansion`() = runComposeUiTest {
        val first = group(
            "a", "Source A", 0, errorCode = "http", lastAttemptAt = 1_700_000_120_000,
            profiles = listOf(DesktopSubscriptionProfile("one", "First node", profileJson("a.example"))),
        )
        val second = group(
            "b", "Source B", 1,
            profiles = listOf(DesktopSubscriptionProfile("two", "Second node", profileJson("b.example"))),
        )
        val initial = Model(snapshot = stopped, subscriptions = listOf(first, second))
        val update = render(initial, mutableListOf())
        val one = onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "a:one")
        val two = onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "b:two")
        val message = "сервер вернул ошибку HTTP"
        val error = onNodeWithText("Ошибка обновления: $message")
        val status = onNode(hasTestTag("singbox-group-toggle-a") and hasText(message, substring = true))

        status.assertIsDisplayed()
        onNodeWithTag("singbox-group-toggle-b").assertIsDisplayed()
        one.assertDoesNotExist()
        two.assertDoesNotExist()
        error.assertDoesNotExist()

        toggleSingboxGroup("a")
        status.assertIsDisplayed()
        one.assertIsDisplayed()
        error.assertIsDisplayed()
        two.assertDoesNotExist()
        toggleSingboxGroup("b")
        one.assertDoesNotExist()
        error.assertDoesNotExist()
        two.assertIsDisplayed()
        toggleSingboxGroup("b")
        two.assertDoesNotExist()
        one.assertDoesNotExist()

        toggleSingboxGroup("a")
        error.assertIsDisplayed()
        update(initial.copy(subscriptions = listOf(second)))
        onNodeWithTag("singbox-group-toggle-a").assertDoesNotExist()
        update(initial)
        status.assertIsDisplayed()
        one.assertDoesNotExist()
        error.assertDoesNotExist()
    }

    @Test
    fun `subscription collapse retains cached profile selection at 360 dp`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val node = DesktopSubscriptionProfile("node", "Alpha node", profileJson("a.example"))
        render(
            Model(snapshot = stopped, subscriptions = listOf(group("a", "Source", 0, profiles = listOf(node)))),
            events,
            width = 360,
        )
        singboxText("Цепочка sing-box").assertIsDisplayed()
        singboxText("Цепочка не настроена").assertIsDisplayed()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:a")
        onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "a:node").assertDoesNotExist()
        singboxGroupText("a", "Source").assertIsDisplayed().assertIsEnabled()
        refreshGroup("a").assertIsDisplayed().assertIsEnabled()
        deleteGroup("a").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("singbox-group-auto-a").assertIsDisplayed().assertIsEnabled()
        groupMenuAction("a", "Изменить").assertIsDisplayed().assertIsEnabled()
        onNodeWithText("Сведения").assertIsDisplayed().assertIsEnabled()
        onNodeWithText("Исключить страны").assertIsDisplayed().assertIsEnabled()
        onNodeWithText("Отключить автообновление").assertIsDisplayed().assertIsEnabled()
        onNodeWithText("Переместить вверх").assertIsNotEnabled()
        onNodeWithText("Переместить вниз").assertIsNotEnabled()
        dismissMenu()
        toggleSingboxGroup("a")
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:a:node")
        singboxText("Alpha node").assertIsDisplayed()
        onNodeWithTag("singbox-profile-menu-node").assertIsDisplayed().assertIsEnabled().performClick()
        onNodeWithText("Закрепить").assertIsDisplayed().assertIsEnabled()
        dismissMenu()
        toggleSingboxGroup("a")
        onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "a:node").assertDoesNotExist()
        toggleSingboxGroup("a")
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:a:node")
        click("Alpha node")
        assertEquals(listOf("select:node"), events)
    }

    @Test
    fun `compact subscriptions wrap actions and allow selection by profile name`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val node = DesktopSubscriptionProfile("node", "Alpha node", profileJson("a.example"))
        render(
            Model(snapshot = stopped, subscriptions = listOf(group("a", "Source", 0, profiles = listOf(node)))),
            events,
            width = 320,
        )

        deleteGroup("a").assertIsDisplayed()
        groupMenuAction("a", "Изменить").assertIsEnabled()
        dismissMenu()
        toggleSingboxGroup("a")
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:a:node")
        singboxText("Alpha node").assertIsDisplayed().performClick()
        assertEquals(listOf("select:node"), events)
    }

    @Test
    fun `subscription cards show the latest refresh outcome`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(
            Model(
                snapshot = stopped,
                subscriptions = listOf(
                    group("ok", "Working source", 0, lastAttemptAt = 1_700_000_060_000),
                    group("failed", "Failed source", 1, errorCode = "timeout", lastAttemptAt = 1_700_000_120_000),
                ),
            ),
            events,
        )

        openDetails("ok")
        singboxText("Последняя проверка:", substring = true).assertExists()
        singboxText("успешно", substring = true).assertExists()
        closeDetails()
        openDetails("failed")
        singboxText("Последняя проверка:", substring = true).assertExists()
        singboxText("ошибка", substring = true).assertExists()
        singboxText("Показаны данные предыдущей загрузки: обновить серверы не удалось.").assertExists()
        closeDetails()
    }

    @Test
    fun `first subscription refresh failure does not claim cached data is shown`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(
            Model(
                snapshot = stopped,
                subscriptions = listOf(
                    group(
                        "first-load-failed",
                        "First load failed",
                        0,
                        errorCode = "timeout",
                        lastAttemptAt = 1_700_000_120_000,
                    )
                        .copy(lastUpdated = 0, profiles = emptyList()),
                ),
            ),
            events,
        )

        toggleSingboxGroup("first-load-failed")
        singboxText("Ошибка обновления: сервер не ответил вовремя").assertExists()
        onNodeWithText("Показаны данные предыдущей загрузки: обновить серверы не удалось.").assertDoesNotExist()
    }

    @Test
    fun `subscription edits and TLS retry respect store and refresh state`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profile = DesktopSubscriptionProfile("secure-node", "Secure node", profileJson("node.example"))
        val subscription = group(
            id = "secure-source",
            name = "Secure source",
            order = 0,
            errorCode = "tls_certificate",
            profiles = listOf(profile),
        )
        val update = render(
            Model(snapshot = stopped, subscriptions = listOf(subscription), storeAvailable = false),
            events,
        )

        openAddMenu()
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        dismissMenu()
        onNodeWithTag("singbox_refresh_all_button").assertIsNotEnabled()
        openDetails("secure-source")
        singboxText("Повторить без проверки сертификата").assertIsNotEnabled()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped, subscriptions = listOf(subscription), refreshing = "secure-source"))
        singboxText("Повторить без проверки сертификата").assertIsNotEnabled()
        closeDetails()
        groupMenuAction("secure-source", "Изменить").assertIsNotEnabled()
        dismissMenu()

        update(Model(snapshot = stopped, subscriptions = listOf(subscription)))
        groupMenuAction("secure-source", "Изменить").performClick()
        singboxNode(hasSetTextAction() and hasText("https://secure-source.example/sub"))
            .performTextReplacement(" ")
        singboxText("Сохранить подписку").assertIsNotEnabled()
        assertTrue(events.none { it.startsWith("edit:") }, events.toString())

        singboxNode(hasSetTextAction() and hasText(" "))
            .performTextReplacement("https://secure-source.example/sub")
        singboxText("Сохранить подписку").assertIsEnabled()
        singboxText("Сохранить подписку").performClick()
        waitForIdle()
        assertTrue("edit:secure-source:Secure source:https://secure-source.example/sub" in events, events.toString())

        openDetails("secure-source")
        click("Повторить без проверки сертификата")
        singboxText("Отключить проверку TLS?").assertIsDisplayed()
        onNode(hasText("Отмена") and hasAnyAncestor(hasAnyDescendant(hasText("Доверять и повторить"))))
            .performClick()
        waitForIdle()
        assertTrue(events.none { it.startsWith("insecure:") }, events.toString())

        click("Повторить без проверки сертификата")
        singboxText("Доверять и повторить").performClick()
        waitForIdle()
        assertTrue("insecure:secure-source" in events, events.toString())
    }

    @Test
    fun `TLS confirmation waits for disconnect and other sessions to finish`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Source", 0, errorCode = "tls_certificate")
        val initial = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(initial, events)
        openDetails("one")
        click("Повторить без проверки сертификата")
        val confirm = "Доверять и повторить"
        val stopping = stopped.copy(state = DesktopVpnController.State.STOPPING, disconnecting = true)
        update(initial.copy(snapshot = stopping))
        singboxText(confirm).assertIsNotEnabled()
        update(initial.copy(anotherSession = true))
        singboxText(confirm).assertIsNotEnabled()
        assertTrue(events.isEmpty())
        update(initial)
        singboxText(confirm).assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf("insecure:one"), events)
    }

    @Test
    fun `TLS confirmation cannot follow a replaced source or bypass a busy store`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Source", 0, errorCode = "tls_certificate")
        val initial = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(initial, events)
        val confirm = "Доверять и повторить"
        openDetails("one")
        click("Повторить без проверки сертификата")
        singboxText(confirm).assertIsEnabled()
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        singboxText(confirm).assertIsNotEnabled()
        update(initial.copy(storeAvailable = false))
        singboxText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(url = "https://changed.example/sub"))))
        singboxText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(lastRefreshErrorCode = null))))
        singboxText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = emptyList()))
        singboxText(confirm).assertIsNotEnabled()
        singboxText("Отмена").performClick()
        waitForIdle()
        onNodeWithText(confirm).assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `cached subscription profile remains selected after refresh failure`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val expectedHosts = (1..6).map { "node-$it.example" }
        val sourceJson = profileJsonWithServers(expectedHosts)
        val subscriptionProfile = DesktopSubscriptionProfile("cached-profile", "Cached profile", sourceJson)
        val cachedSource = group(
            id = "cached-source",
            name = "Cached source",
            order = 0,
            errorCode = "timeout",
            profiles = listOf(subscriptionProfile),
            lastAttemptAt = 1_700_000_120_000,
        )
        val cachedProfile = cachedSource.profiles.single { it.id == subscriptionProfile.id }
        val profile = SingboxDesktopProfile.parse(cachedProfile.profileJson)
        assertEquals(expectedHosts, profile.upstreamHosts)

        render(
            Model(
                profile = profile,
                profileId = subscriptionProfile.id,
                savedProfileId = subscriptionProfile.id,
                snapshot = stopped,
                subscriptions = listOf(cachedSource),
                selectedSubscriptionProfileId = subscriptionProfile.id,
            ),
            events,
        )

        toggleSingboxGroup("cached-source")
        singboxText("Cached profile").assertIsSelected()
        openLocalProfile()
        singboxText("Выбор сохранён").assertIsNotEnabled()
        closeLocalProfile()
        toggleSingboxGroup("cached-source")
        openDetails("cached-source")
        singboxText("Показаны данные предыдущей загрузки: обновить серверы не удалось.")
            .assertExists()
        assertTrue(onAllNodesWithText("сервер не ответил вовремя").fetchSemanticsNodes().isNotEmpty())
        closeDetails()
        assertTrue(events.isEmpty(), events.toString())
    }

    @Test
    fun `subscription expiry is shown in local date format`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val expiryDate = 1_800_000_000L
        render(
            Model(
                snapshot = stopped,
                subscriptions = listOf(
                    group("expiry", "Expiry source", 0).copy(expiryDate = expiryDate),
                    group("unknown-expiry", "Other source", 1).copy(expiryDate = Long.MAX_VALUE),
                ),
            ),
            events,
        )

        val expected = "Подписка до: ${DesktopLogTimestampFormatter.format(
            java.time.Instant.ofEpochSecond(expiryDate),
        )}"
        openDetails("expiry")
        singboxText(expected).assertExists()
        closeDetails()
        openDetails("unknown-expiry")
        singboxText("Срок подписки не указан.").assertExists()
        closeDetails()
        singboxText("Other source").assertExists()
        onNodeWithText("Подписка до: ${java.time.Instant.ofEpochSecond(expiryDate)}").assertDoesNotExist()
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxProbeConfirmationScreenTest {
    @Test
    fun `open probe confirmation follows subscription removal and restoration`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(snapshot = stopped, subscriptions = listOf(group("one", "One", 0)))
        val update = render(initial, events)
        val confirm = DesktopStrings.get("singbox_probe_all_privacy_confirm", "ru")
        val title = DesktopStrings.get("singbox_probe_all_privacy_title", "ru")

        onNodeWithTag("singbox_ping_all_button").assertIsEnabled().performClick()
        onNodeWithText(title).assertExists()
        update(initial.copy(subscriptions = emptyList()))
        onNodeWithText(confirm).assertIsNotEnabled()
        assertTrue(events.isEmpty(), events.toString())
        update(initial)
        onNodeWithText(confirm).assertIsEnabled().performClick()
        onNodeWithText(title).assertDoesNotExist()
        assertEquals(listOf("probe:null"), events)
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxSubscriptionPolicyScreenTest {
    @Test
    fun `chain pair switch sends both choices and is disabled during an active session`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(snapshot = stopped)
        val update = render(initial, events)
        singboxNode(hasTestTag("singbox_bye_dpi_chain")).assertIsEnabled().performClick()
        assertEquals(listOf("engine-chain:true"), events)
        update(initial.copy(engineChain = true))
        singboxNode(hasTestTag("singbox_bye_dpi_chain")).performClick()
        assertEquals(listOf("engine-chain:true", "engine-chain:false"), events)
        update(initial.copy(engineChain = true, anotherSession = true))
        singboxNode(hasTestTag("singbox_bye_dpi_chain")).assertIsNotEnabled()
    }

    @Test
    fun `unavailable pair stays visible only when saved and can be turned off`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(snapshot = stopped, engineChainAvailable = false)
        val update = render(initial, events)
        onNodeWithTag("singbox_bye_dpi_chain").assertDoesNotExist()
        update(initial.copy(engineChain = true))
        singboxText("Sing-box → ByeDPI").assertExists()
        singboxNode(hasTestTag("singbox_bye_dpi_chain")).assertIsEnabled().performClick()
        assertEquals(listOf("engine-chain:false"), events)
    }

    @Test
    fun `advanced ping remains disabled during probe and cleanup while main can cancel`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(
            snapshot = stopped, advanced = true, subscriptions = listOf(group("one", "One", 0)),
            probe = SingboxProbePresentation(running = true, total = 3, pending = setOf("node"), error = "failure"),
        )
        val update = render(initial, events)
        onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsNotEnabled()
        onNodeWithText(DesktopStrings.get("singbox_ping_all_button", "ru")).assertExists()
        onNodeWithText("failure").assertDoesNotExist()
        onNodeWithText("2 / 3").assertDoesNotExist()
        onNodeWithTag("singbox-sort-name").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_adv_refresh_all").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_restore_defaults_button").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_advanced_back").performClick()
        onNodeWithTag("singbox_cancel_ping_button").performClick()
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Состояние").performClick()
        onNodeWithText("failure").assertExists()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        onNodeWithTag("singbox_advanced_settings_button").assertExists()
        update(initial.copy(advanced = false, probe = initial.probe.copy(running = false, cleanupPending = true)))
        onNodeWithTag("singbox_cancel_ping_button").performClick()

        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox-sort-name").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_adv_refresh_all").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_restore_defaults_button").performScrollTo().assertIsNotEnabled()
        update(initial.copy(probe = SingboxProbePresentation()))
        onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("stop", "stop", "probe:null"), events)
    }

    @Test
    fun `advanced navigation invokes the current callbacks`() = runComposeUiTest {
        val events = mutableListOf<String>()
        var advanced by mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                SingboxProfileSettingsScreen(
                    advanced = advanced,
                    navigation = SingboxNavigationActions(
                        onAdvancedBack = {
                            events += "back"
                            advanced = false
                        },
                        onOpenAdvanced = {
                            events += "open"
                            advanced = true
                        },
                    ),
                    importInputs = SingboxImportInputs(null, null, null, null, null),
                    connectionSnapshot = stopped,
                    onImport = { false },
                    onSaveSelection = {},
                )
            }
        }

        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        assertEquals(listOf("open", "back"), events)
    }

    @Test
    fun `group policy controls automatic selection exclusions and pin`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group(
            "source", "Source", 0,
            profiles = listOf(
                DesktopSubscriptionProfile("node", "🇩🇪 Berlin", profileJson("node.example")),
                DesktopSubscriptionProfile("node2", "🇫🇷 Paris", profileJson("two.example")),
                DesktopSubscriptionProfile("node3", "🇮🇹 Rome", profileJson("three.example")),
            ),
        )
        val initial = Model(
            snapshot = stopped, subscriptions = listOf(source), excluded = mapOf("source" to setOf("DE")),
        )
        val update = render(initial, events, width = 360)
        singboxNode(hasTestTag("singbox-group-menu-source") and hasContentDescription("Настройки")).assertIsDisplayed()
        singboxNode(hasTestTag("singbox-group-auto-source")).performClick()
        assertTrue("groupAuto:source" in events)
        toggleSingboxGroup("source")
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:source:node2")
        click("🇫🇷 Paris")
        assertTrue("select:node2" in events)
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:source")
        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Исключить страны").performClick()
        onNodeWithTag("singbox-country-DE").performClick()
        onNodeWithTag("singbox-country-FR").performClick()
        onNodeWithTag("singbox-country-IT").performClick()
        onNodeWithText("Сохранить").performClick()
        assertEquals(listOf("countries:source:FR,IT"), events.filter { it.startsWith("countries:") })
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:source:node")
        singboxNode(hasTestTag("singbox-profile-menu-node")).performClick()
        onNodeWithText("Закрепить").performClick()
        assertTrue("pin:node:true" in events)
        update(initial.copy(pinned = "node"))
        singboxNode(hasTestTag("singbox-profile-menu-node")).performClick()
        onNodeWithText("Открепить").performClick()
        assertTrue("pin:node:false" in events)
        update(initial.copy(anotherSession = true))
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:source")
        singboxNode(hasTestTag("singbox-group-auto-source")).assertIsNotEnabled()
        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Исключить страны").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun `missing pinned profile can be unpinned from options at 360 dp`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(Model(snapshot = stopped, pinned = "missing"), events, width = 360)
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Открепить").performClick()
        assertTrue("unpin:missing" in events)
    }

    @Test
    fun `missing pin cannot be cleared while another session is active`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(Model(snapshot = stopped, pinned = "missing", anotherSession = true), events, width = 360)
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Открепить").assertIsNotEnabled()
        assertTrue(events.none { it.startsWith("unpin:") })
    }

    @Test
    fun `group menu opens details and controls automatic updates`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group(
            "source", "Source", 0,
            profiles = listOf(
                DesktopSubscriptionProfile("node", "Node", profileJson("node.example")),
            ),
        )
        render(Model(snapshot = stopped, subscriptions = listOf(source)), events)

        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Сведения").performClick()
        onNodeWithText("Серверов: 1", substring = true).assertExists()
        onNodeWithText("Отмена").performClick()
        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Отключить автообновление").performClick()
        assertTrue("auto:source:false" in events)
    }

    @Test
    fun `group menu follows updated automatic refresh state`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("source", "Source", 0)
        val update = render(Model(snapshot = stopped, subscriptions = listOf(source)), events)

        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Отключить автообновление").performClick()
        assertTrue("auto:source:false" in events)
        update(Model(snapshot = stopped, subscriptions = listOf(source.copy(autoUpdate = false))))
        singboxNode(hasTestTag("singbox-group-menu-source")).performClick()
        onNodeWithText("Включить автообновление").performClick()
        assertTrue("auto:source:true" in events)
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxSubscriptionLifecycleScreenTest {
    private fun ComposeUiTest.renderSubscriptions(events: MutableList<String>): (Model) -> Unit {
        val nodeA = DesktopSubscriptionProfile("node-a", "Zulu node", profileJson("a.example"))
        val nodeB = DesktopSubscriptionProfile("node-b", "Alpha node", profileJson("b.example"))
        val selected = SingboxDesktopProfile.parse(nodeA.profileJson)
        return render(
            Model(
                profile = selected,
                profileId = "node-a",
                savedProfileId = "node-a",
                preferencesError = "Настройки не сохранены",
                snapshot = stopped,
                subscriptions = listOf(
                    group("second", "Second", 1, errorCode = "tls_certificate", bytesUsed = 5L * 1024 * 1024),
                    group(
                        "first",
                        "First",
                        0,
                        errorCode = "timeout",
                        insecure = true,
                        profiles = listOf(nodeA, nodeB),
                        bytesRemaining = 9L * 1024 * 1024,
                    ),
                ),
                subscriptionError = "Ошибка хранилища подписок",
                selectedSubscriptionProfileId = "node-a",
                chain = listOf("node-b"),
            ),
            events,
        )
    }

    @Test
    fun `subscription state, refresh, ordering, and chain actions are shown`() = runComposeUiTest {
        val events = mutableListOf<String>()
        renderSubscriptions(events)

        verifySubscriptionInitialState()

        addAction("Загрузить из файла").performClick()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").assertDoesNotExist()
        onNodeWithTag("singbox_refresh_all_button").performClick()
        refreshGroup("first").performClick()
        groupMenuAction("first", "Переместить вверх").assertIsNotEnabled()
        dismissMenu()
        groupMenuAction("second", "Переместить вниз").assertIsNotEnabled()
        dismissMenu()
        openLocalProfile()
        singboxText("Выбор сохранён").assertIsNotEnabled()
        closeLocalProfile()
        toggleSingboxGroup("first")
        groupMenuAction("first", "Переместить вниз").performClick()
        groupMenuAction("second", "Переместить вверх").performClick()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:first:node-b")
        onNodeWithTag("desktop-subscription-profile-first:node-b").performClick()
        onNodeWithTag("desktop-singbox-chain-node-b-remove").performClick()
        assertTrue(
            events.containsAll(
                listOf("import", "refreshAll", "refresh:first", "move:first:1", "move:second:-1"),
            ),
            events.toString(),
        )
        assertTrue(events.any { it.startsWith("select:") })
        assertTrue("chain:node-b:false" in events, events.toString())

        listOf("first", "second").forEach { toggleSubscriptionFlags(it) }
        assertTrue("secure:first" in events, events.toString())
        assertTrue(events.none { it.startsWith("engine-chain:") }, events.toString())
        assertTrue(events.any { it.startsWith("auto:") }, events.toString())
    }

    @Test
    fun `subscriptions can be edited, added, and removed`() = runComposeUiTest {
        val events = mutableListOf<String>()
        renderSubscriptions(events)

        verifyTlsRetryAndEditing(events)
        verifyAddAndRemoveSubscriptions(events)
    }

    @Test
    fun `profile export can be cancelled`() = runComposeUiTest {
        renderSubscriptions(mutableListOf())

        openLocalProfile()
        singboxNode(hasTestTag("desktop-singbox-profile-actions")).performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        singboxText("Экспортировать профиль sing-box?").assertIsDisplayed()
        onAllNodesWithText("Отмена").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        waitForIdle()
        closeLocalProfile()
    }

    @Test
    fun `subscription refresh states are shown`() = runComposeUiTest {
        val update = renderSubscriptions(mutableListOf())
        val nodeA = DesktopSubscriptionProfile("node-a", "Zulu node", profileJson("a.example"))
        verifyRefreshStates(update, nodeA)
    }

    private fun ComposeUiTest.verifyRefreshStates(update: (Model) -> Unit, profile: DesktopSubscriptionProfile) {
        update(
            Model(
                snapshot = stopped,
                subscriptions = listOf(group("first", "First", 0, errorCode = "unknown", profiles = listOf(profile))),
                refreshing = ALL_SUBSCRIPTIONS_REFRESH_ID,
            ),
        )
        openStatus()
        singboxText("Обновляются все подписки…").assertExists()
        singboxText("Для цепочки сначала выберите основной профиль из подписки.").assertExists()
        closeStatus()
        onNodeWithTag("singbox_refresh_all_button").assertDoesNotExist()
        onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertExists()
        toggleSingboxGroup("first")
        singboxText("Ошибка обновления: неизвестная ошибка").assertExists()

        update(Model(snapshot = stopped, subscriptions = listOf(group("first", "First", 0)), refreshing = "first"))
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:first")
        onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                hasAnyAncestor(hasTestTag(DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + "first")),
        ).assertExists()
        groupMenuAction("first", "Изменить").assertIsNotEnabled()
        dismissMenu()
        update(Model(snapshot = stopped, refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        openStatus()
        singboxText("Выполняется автообновление подписок…").assertExists()
        closeStatus()
    }

    private fun ComposeUiTest.verifySubscriptionInitialState() {
        openLocalProfile()
        singboxText("Настройки не сохранены").assertIsDisplayed()
        singboxText("Выбор сохранён").assertExists()
        closeLocalProfile()
        openStatus()
        singboxText("Ошибка хранилища подписок").assertExists()
        closeStatus()
        toggleSingboxGroup("first")
        singboxText("Ошибка обновления: сервер не ответил вовремя").assertExists()
        toggleSingboxGroup("second")
        singboxText("Ошибка обновления: сертификат TLS не прошёл проверку").assertExists()
        toggleSingboxGroup("first")
        openDetails("first")
        singboxText("осталось 9 МБ", substring = true).assertExists()
        closeDetails()
        openDetails("second")
        singboxText("использовано 5 МБ", substring = true).assertExists()
        closeDetails()
        singboxText("Звено 1").assertExists()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:first:node-a")
        onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "first:node-a")
            .assertIsSelected().assertIsEnabled()
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile:first:node-b")
        onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "first:node-b")
            .assertIsNotSelected().assertIsEnabled()
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxSubscriptionSettingsScreenTest {
    @Test
    fun `only cancellable manual refreshes offer the Android cancel action`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val single = Model(
            snapshot = stopped, subscriptions = listOf(group("first", "First", 0)),
            refreshing = "first", cancellable = true,
        )
        val update = render(single, events)
        val cancel = onNodeWithTag("singbox_cancel_refresh_button")
        cancel.assertIsDisplayed().performClick()
        update(single.copy(refreshing = ALL_SUBSCRIPTIONS_REFRESH_ID))
        cancel.assertIsDisplayed().performClick()
        assertEquals(listOf("cancel:first", "cancel:$ALL_SUBSCRIPTIONS_REFRESH_ID"), events)
        update(single.copy(cancellable = false))
        cancel.assertDoesNotExist()
        update(single.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        cancel.assertDoesNotExist()
        update(single.copy(refreshing = null))
        cancel.assertDoesNotExist()
        onNodeWithTag("singbox_refresh_all_button").assertIsEnabled()
    }

    @Test
    fun `background refresh keeps the toolbar stable and reports only in status`() = runComposeUiTest {
        val initial = Model(snapshot = stopped, subscriptions = listOf(group("first", "First", 0)))
        val update = render(initial, mutableListOf())
        onNodeWithTag("singbox_refresh_all_button").assertIsEnabled()
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithTag("singbox_refresh_all_button").assertIsNotEnabled()
        onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        update(initial)
        onNodeWithTag("singbox_refresh_all_button").assertIsEnabled()
        update(initial.copy(backgroundRefreshError = "Background failure"))
        onNodeWithText("Background failure").assertDoesNotExist()
        onNodeWithText("Отмена").assertDoesNotExist()
        mainClock.autoAdvance = false
        update(initial.copy(subscriptionError = "Manual failure"))
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithText("Manual failure").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Manual failure").assertIsDisplayed()
        mainClock.autoAdvance = true
        update(initial)
        addAction("Добавить подписку").performClick()
        update(
            initial.copy(
                subscriptionError = "Manual failure", backgroundRefreshError = "Background failure",
                addSubscriptionError = "Add failure",
            ),
        )
        onNodeWithText("Add failure").assertExists()
        onNodeWithText("Manual failure").assertDoesNotExist()
        onNodeWithText("Background failure").assertDoesNotExist()
        onNodeWithText("Отмена").performClick()
        openStatus()
        singboxText("Background failure").assertExists()
        singboxText("Manual failure").assertExists()
        closeStatus()
    }

    @Test
    fun `manual import uses shared dialog and submits group and links once`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(Model(snapshot = stopped), events)
        addAction("Добавить ссылки вручную").performClick()
        onNodeWithText("Разобрать ссылки").assertDoesNotExist()
        onNodeWithTag("singbox_manual_name").performTextReplacement("Local")
        onNodeWithTag("singbox_manual_input").performTextReplacement("trojan://p@edge.example:443#First")
        onNodeWithTag("singbox_manual_save").performClick()
        assertEquals(listOf("manual:Local:trojan://p@edge.example:443#First"), events)
    }

    @Test
    fun `manual profile states and share-link import are rendered`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val manual = SingboxDesktopProfile.parse(profileJson("manual.example", port = 10820))
        val update = render(Model(snapshot = stopped), events)

        onNodeWithText("Для системного TUN нужен профиль sing-box с внутренним входом SOCKS5 на 127.0.0.1.")
            .assertDoesNotExist()
        openAddMenu()
        onNodeWithText("Загрузить из файла").assertIsEnabled()
        dismissMenu()
        addAction("Добавить ссылки вручную").performClick()

        onNodeWithTag("singbox_manual_name").performTextReplacement("Local")
        onNodeWithTag("singbox_manual_input").performTextReplacement("trojan://p@trojan.example:443#Trojan")
        onNodeWithTag("singbox_manual_save").performClick()
        assertEquals(1, events.count { it.startsWith("manual:") })
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
        onNodeWithTag("singbox_advanced_back").performClick()
        update(Model(profile = manual, profileId = "manual", importError = "Неверный JSON", snapshot = stopped))
        openLocalProfile()
        onNodeWithText("Внутренний вход TUN · SOCKS5").assertDoesNotExist()
        onNodeWithText("127.0.0.1:10820").assertDoesNotExist()
        singboxText("Неверный JSON").assertExists()
        click("Сохранить выбранный профиль")
        assertTrue("save" in events, events.toString())

        update(Model(savedProfileId = "gone", snapshot = stopped))
        singboxText("Ранее выбранный профиль sing-box недоступен.", substring = true).assertExists()

        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").assertDoesNotExist()
        val active = Model(
            snapshot = stopped.copy(state = DesktopVpnController.State.ACTIVE_UNVERIFIED),
            tunStatusKey = null,
        )
        update(active)
        onNodeWithText("Доступ в интернет не подтверждён").assertDoesNotExist()
        onNodeWithText("Подключено").assertDoesNotExist()
        onNodeWithTag("singbox_add_button").assertIsEnabled()
        update(
            active.copy(
                snapshot = stopped.copy(state = DesktopVpnController.State.VERIFIED),
                tunStatusKey = "main_status_connected",
            ),
        )
        openStatus()
        singboxText("Подключено").assertExists()
        closeStatus()
        update(Model(snapshot = stopped, anotherSession = true))
        onNodeWithTag("singbox_add_button").assertIsNotEnabled()
    }

    @Test
    fun `disconnecting session disables manual import and share-link parsing`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(Model(snapshot = stopped), events)
        addAction("Добавить ссылки вручную").performClick()
        update(Model(snapshot = stopped.copy(state = DesktopVpnController.State.STOPPING, disconnecting = true)))

        onNodeWithTag("singbox_add_button").assertIsNotEnabled()
        onNodeWithTag("singbox_manual_input").assertIsNotEnabled()
        onNodeWithTag("singbox_manual_save").assertIsNotEnabled()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped.copy(disconnecting = true)))
        onNodeWithTag("singbox_add_button").assertIsNotEnabled()
        onNodeWithTag("singbox_manual_input").assertIsNotEnabled()

        update(Model(snapshot = stopped))
        onNodeWithTag("singbox_manual_input").assertIsEnabled()
        onNodeWithText("Отмена").performClick()
        openAddMenu()
        onNodeWithText("Загрузить из файла").assertIsEnabled()
        dismissMenu()
    }

    @Test
    fun `pending connection blocks import and subscription error matrix is explained`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val errorGroups = listOf(
            "dns",
            "http",
            "no_profiles",
            "body_too_large",
            "invalid_url",
            "unrecognized",
        ).mapIndexed { index, code ->
            group("error-$index", "Error $index", index, errorCode = code)
                .let { if (code == "invalid_url") it.copy(url = "not a URL") else it }
        }
        val update = render(Model(snapshot = stopped, subscriptions = errorGroups), events)
        addAction("Добавить ссылки вручную").performClick()
        update(Model(snapshot = stopped.copy(operationPending = true), subscriptions = errorGroups))

        onNodeWithTag("singbox_add_button").assertIsNotEnabled()
        onNodeWithTag("singbox_manual_save").assertIsNotEnabled()
        onNodeWithText("Отмена").performClick()
        listOf(
            "адрес сервера не найден",
            "сервер вернул ошибку HTTP",
            "не найдено поддерживаемых серверов",
            "ответ подписки слишком большой",
            "некорректный URL подписки",
            "неизвестная ошибка",
        ).forEachIndexed { index, message ->
            toggleSingboxGroup(errorGroups[index].id)
            singboxText("Ошибка обновления: $message").assertExists()
        }
        openDetails("error-4")
        singboxText("Источник подписки", substring = true).assertExists()
        closeDetails()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped, subscriptions = errorGroups))
        openAddMenu()
        onNodeWithText("Загрузить из файла").assertIsEnabled()
        dismissMenu()
        refreshGroup("error-0").performClick()
        assertTrue("refresh:error-0" in events, events.toString())
    }

    @Test
    fun `manual import retains input after failure and recovers after correction`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(Model(snapshot = stopped, manualSaveFailure = true), events)
        addAction("Добавить ссылки вручную").performClick()
        onNodeWithTag("singbox_manual_input").performTextReplacement("not a link")
        onNodeWithTag("singbox_manual_save").performClick()
        update(Model(snapshot = stopped, manualSaveFailure = true, manualImportError = "Import failed"))
        singboxText("Import failed").assertExists()
        onNodeWithTag("singbox_manual_input").performTextReplacement("trojan://p@edge.example:443#Primary")
        onNodeWithText("Import failed").assertDoesNotExist()
        update(Model(snapshot = stopped))
        onNodeWithTag("singbox_manual_save").performClick()
        assertEquals(listOf("manual::not a link", "manual::trojan://p@edge.example:443#Primary"), events)
        onNodeWithTag("singbox_manual_input").assertDoesNotExist()
    }

    @Test
    fun `late file import failure preserves an open manual form`() = runComposeUiTest {
        val update = render(Model(snapshot = stopped), mutableListOf())
        addAction("Добавить ссылки вручную").performClick()
        onNodeWithTag("singbox_manual_input").performTextReplacement("my unsaved input")
        update(Model(snapshot = stopped, manualFileImport = "file" to "invalid file text"))
        onNodeWithTag("singbox_manual_input").assertTextContains("my unsaved input")
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_manual_input").assertDoesNotExist()
    }

    @Test
    fun `manual dialog cannot be dismissed during atomic persistence`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(Model(snapshot = stopped), events)
        addAction("Добавить ссылки вручную").performClick()
        onNodeWithTag("singbox_manual_input").performTextReplacement("pending input")
        update(Model(snapshot = stopped, manualImportInProgress = true, manualImportCommitting = true))
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_manual_input").assertTextContains("pending input")
        assertTrue("manual-cancel" !in events)
        update(Model(snapshot = stopped, manualImportInProgress = true))
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_manual_input").assertDoesNotExist()
        assertTrue("manual-cancel" in events)
    }

    @Test
    fun `manual form closes only after asynchronous success`() = runComposeUiTest {
        val update = render(Model(snapshot = stopped, manualSaveFailure = true), mutableListOf())
        addAction("Добавить ссылки вручную").performClick()
        onNodeWithTag("singbox_manual_input").performTextReplacement("hy2://p@example.com:443")
        onNodeWithTag("singbox_manual_save").performClick()
        onNodeWithTag("singbox_manual_input").assertExists()
        update(
            Model(snapshot = stopped, manualSaveFailure = true, manualImportSuccess = "" to "hy2://p@example.com:443"),
        )
        onNodeWithTag("singbox_manual_input").assertDoesNotExist()
    }

    @Test
    fun `dismissing manual form cancels its pending import`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(Model(snapshot = stopped), events)
        addAction("Добавить ссылки вручную").performClick()
        update(Model(snapshot = stopped, manualImportInProgress = true))
        onNodeWithText("Отмена").performClick()
        assertTrue("manual-cancel" in events)
    }

    @Test
    fun `saved selection and cancelled export keep profile and subscription form intact`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profile = SingboxDesktopProfile.parse(profileJson("saved.example"))
        render(Model(profile = profile, profileId = "saved", savedProfileId = "saved", snapshot = stopped), events)
        openLocalProfile()
        singboxText("Выбор сохранён").assertIsNotEnabled()
        singboxNode(hasTestTag("desktop-singbox-profile-actions")).performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        singboxText("JSON-файл содержит адреса серверов", substring = true).assertExists()
        onAllNodesWithText("Отмена").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        waitForIdle()
        onNodeWithText("Выбрать файл").assertDoesNotExist()
        singboxText("Выбор сохранён").assertIsNotEnabled()
        assertTrue(events.isEmpty())
        closeLocalProfile()
        addAction("Добавить подписку").performClick()
        singboxNode(hasSetTextAction() and hasText("Название")).performTextReplacement(" Personal ")
        singboxNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement(" https://sub.example/feed ")
        onNodeWithTag("singbox_add_group_confirm").performClick()
        assertEquals(listOf("add:Personal:https://sub.example/feed"), events)
    }

    @Test
    fun `remove confirmation follows store availability and a disappearing subscription`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Personal", 0, errorCode = "tls_certificate", insecure = true)
        val model = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(model, events)
        onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
        deleteGroup("one").performClick()
        singboxText("Удалить подписку?").assertExists()
        update(model.copy(storeAvailable = false))
        singboxText("Удалить").assertIsNotEnabled()
        update(model.copy(subscriptions = emptyList()))
        singboxText("Источник больше не доступен.").assertExists()
        singboxText("Удалить").assertIsNotEnabled()
        singboxText("Отмена").performClick()
        waitForIdle()
        update(model)
        onNodeWithText("Удалить подписку?").assertDoesNotExist()
        deleteGroup("one").assertIsEnabled()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `imported Android local group permits rename and selection but has no network refresh controls`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            val profile = DesktopSubscriptionProfile("local-node", "Local node", profileJson("local.example"))
            val source = group("local", "Android local", 0, profiles = listOf(profile))
                .copy(url = "", autoUpdate = false)
            render(Model(snapshot = stopped, subscriptions = listOf(source)), events)
            openDetails("local")
            singboxText("Локальная группа").assertIsDisplayed()
            closeDetails()
            groupMenuAction("local", "Изменить").assertIsEnabled().performClick()
            onAllNodesWithText("Обновить").assertCountEquals(0)
            onAllNodesWithText("Обновлять автоматически").assertCountEquals(0)
            singboxNode(hasSetTextAction() and hasText("Android local")).performTextReplacement("Renamed local")
            click("Сохранить подписку")
            assertTrue("edit:local:Renamed local:" in events, events.toString())
            toggleSingboxGroup("local")
            click("Local node")
            assertTrue(events.any { "local-node" in it }, events.toString())
        }

    @Test
    fun `subscription editing cannot overwrite a replaced or removed source`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Personal", 0)
        val initial = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(initial, events)
        groupMenuAction("one", "Изменить").performClick()
        singboxText("Сохранить подписку").assertIsEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(url = "https://changed.example/sub"))))
        singboxText("Сохранить подписку").assertIsNotEnabled()
        singboxText("Подписка изменилась или удалена. Отмените изменение и откройте источник заново.")
            .assertExists()
        update(initial.copy(subscriptions = emptyList()))
        singboxText("Сохранить подписку").assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(lastUpdated = 42))))
        singboxText("Сохранить подписку").assertIsEnabled()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        openAddMenu()
        onNodeWithText("Добавить подписку").assertIsEnabled()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `selecting primary profile unlocks only other chain entries and busy states freeze it`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profiles = listOf("Alpha", "Beta", "Gamma").map { name ->
            DesktopSubscriptionProfile(name, name, profileJson("${name.lowercase()}.example"))
        }
        val group = group("source", "Servers", 0, profiles = profiles)
        val initial = Model(snapshot = stopped, subscriptions = listOf(group))
        val update = render(initial, events)
        onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
        toggleSingboxGroup("source")
        click("Beta")
        val selected = initial.copy(selectedSubscriptionProfileId = "Beta")
        update(selected)
        singboxText("Beta").assertIsSelected().assertIsEnabled().performClick()
        assertEquals(2, events.count { it == "select:Beta" })
        onNodeWithTag("singbox_chain_add").assertIsEnabled().performClick()
        onAllNodesWithText("Beta").assertCountEquals(1)
        onAllNodesWithText("Gamma").let { it[it.fetchSemanticsNodes().lastIndex].assertIsEnabled().performClick() }
        val chained = selected.copy(chain = listOf("Gamma", "Alpha"))
        update(chained)
        onNodeWithTag("desktop-singbox-chain-Alpha-remove").assertIsEnabled()
        listOf(
            chained.copy(storeAvailable = false),
            chained.copy(anotherSession = true),
            chained.copy(refreshing = "source"),
            chained.copy(snapshot = stopped.copy(operationPending = true)),
        ).forEach { busy ->
            update(busy)
            onNodeWithTag("desktop-singbox-chain-Gamma-remove").assertIsNotEnabled()
            onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "source:Alpha").assertIsNotEnabled()
            onNodeWithTag("desktop-singbox-chain-Gamma-up").assertIsNotEnabled()
            onNodeWithTag("desktop-singbox-chain-Gamma-down").assertIsNotEnabled()
        }
        update(chained.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "source:Alpha").assertIsEnabled()
        singboxText("Beta").assertIsSelected().assertIsEnabled()
        onNodeWithTag("desktop-singbox-chain-Gamma-remove").assertIsNotEnabled()
        onNodeWithTag("desktop-singbox-chain-Gamma-up").assertIsNotEnabled()
        update(chained)
        onNodeWithTag("desktop-singbox-chain-Alpha-remove").performClick()
        assertEquals(listOf("select:Beta", "select:Beta", "chain:Gamma:true", "chain:Alpha:false"), events)
    }

    @Test
    fun `a missing hop without a name uses its step once and the primary remains hidden`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profiles = listOf("Alpha", "Beta", "Gamma").map { name ->
            DesktopSubscriptionProfile(name, name, profileJson("${name.lowercase()}.example"))
        }
        val initial = Model(
            snapshot = stopped,
            subscriptions = listOf(group("source", "Servers", 0, profiles = profiles)),
            selectedSubscriptionProfileId = "Beta",
            chain = listOf("missing", "Beta", "Gamma"),
        )
        val update = render(initial, events)
        onNodeWithText("Звено 1").assertExists()
        onNodeWithText("missing").assertDoesNotExist()
        onNodeWithTag("desktop-singbox-chain-missing-down").assertIsNotEnabled()
        onNodeWithTag("desktop-singbox-chain-Gamma-up").assertIsNotEnabled()
        onNodeWithText("Недоступный узел 1").assertDoesNotExist()
        update(initial.copy(storeAvailable = false))
        onNodeWithTag("desktop-singbox-chain-missing-remove").assertIsNotEnabled()
        onNodeWithText("Звено 1").assertExists()
        onNodeWithText("missing").assertDoesNotExist()
        update(initial)
        onNodeWithText(DesktopStrings.get("desktop_singbox_chain_missing", "ru")).assertDoesNotExist()
        onNodeWithTag("desktop-singbox-chain-missing-remove").assertIsEnabled().performClick()
        onNodeWithTag("desktop-singbox-chain-Beta-remove").assertDoesNotExist()
        onNodeWithTag("desktop-singbox-chain-Gamma-remove").assertIsEnabled().performClick()
        assertEquals(listOf("missing:missing", "chain:Gamma:false"), events)
    }

    @Test
    fun `the full chain remains removable inline even with no profiles`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val chain = (1..MAX_SINGBOX_CHAIN_PROFILES).map { "expired-$it" }
        val initial = Model(snapshot = stopped, subscriptions = emptyList(), chain = chain)
        val update = render(initial, events)
        onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
        val remove = onNodeWithTag("desktop-singbox-chain-${chain.last()}-remove")
        onNodeWithText("Звено ${chain.size}").assertExists()
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        remove.assertIsNotEnabled()
        assertEquals(emptyList<String>(), events)
        update(initial)
        remove.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("missing:${chain.last()}"), events)
    }

    @Test
    fun `TLS failure on an already trusted source does not prompt again and removal follows its id`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            val first = group("first", "First", 0)
            val second = group("second", "Second", 1, errorCode = "tls_certificate", insecure = true)
            val initial = Model(snapshot = stopped, subscriptions = listOf(first, second))
            val update = render(initial, events)
            openDetails("second")
            singboxText("Не проверять сертификат TLS").assertExists()
            onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
            closeDetails()
            deleteGroup("second").performClick()
            singboxText("Группа «Second»", substring = true).assertExists()
            val renamed = second.copy(name = "Updated", userOrder = 0)
            update(initial.copy(subscriptions = listOf(renamed, first.copy(userOrder = 1))))
            singboxText("Группа «Updated»", substring = true).assertExists()
            val confirmations = onAllNodesWithText("Удалить")
            confirmations[confirmations.fetchSemanticsNodes().lastIndex].performClick()
            waitForIdle()
            assertEquals(listOf("remove:second"), events)
        }

    @Test
    fun `advanced settings remain editable during an active session without starting a probe`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(
            snapshot = stopped.copy(state = DesktopVpnController.State.VERIFIED),
            advanced = true, subscriptions = listOf(group("one", "One", 0)),
        )
        val update = render(initial, events)
        onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
        onNodeWithTag("singbox-sort-name").assertIsEnabled().performClick()
        singboxText("Google").assertIsEnabled().performClick()
        onNodeWithTag("singbox_probe_timeout_slider").performScrollTo().assertIsEnabled()
        onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_restore_defaults_button").performScrollTo().assertIsNotEnabled()
        assertEquals(listOf("sort:true", "dns:google"), events)
        update(initial.copy(snapshot = initial.snapshot.copy(operationPending = true)))
        onNodeWithTag("singbox-sort-name").performScrollTo().assertIsNotEnabled()
        singboxText("Google").assertIsNotEnabled()
        onNodeWithTag("singbox_probe_timeout_slider").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `advanced controls update sorting and refresh subscriptions`() = runComposeUiTest {
        val events = mutableListOf<String>()
        render(Model(snapshot = stopped, advanced = true, subscriptions = listOf(group("one", "One", 0))), events)
        onNodeWithTag("singbox-sort-name").performClick()
        onNodeWithTag("singbox_adv_refresh_all").performScrollTo().performClick()
        assertEquals(listOf("sort:true", "refreshAll"), events)
    }

    @Test
    fun `source editor truncates pasted values and keeps its draft across refresh`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(snapshot = stopped)
        val update = render(initial, events)
        val name = "Я".repeat(128)
        val prefix = "https://example.org/"
        val url = prefix + "x".repeat(4096 - prefix.length)
        addAction("Добавить подписку").performClick()
        singboxNode(hasSetTextAction() and hasText("Название")).performTextReplacement(name + "extra")
        onNodeWithTag("singbox_add_group_confirm").assertIsEnabled().performClick()
        onNodeWithText("Укажите URL подписки").assertExists()
        assertTrue(events.isEmpty(), events.toString())
        singboxNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement(url + "extra")
        onNodeWithText("Укажите URL подписки").assertDoesNotExist()
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithTag("singbox_add_group_confirm").assertIsNotEnabled()
        singboxText("Название").assertIsNotEnabled()
        singboxText("URL подписки").assertIsNotEnabled()
        update(initial)
        singboxNode(hasSetTextAction() and hasText(name)).assertIsEnabled()
        singboxNode(hasSetTextAction() and hasText(url)).assertIsEnabled()
        onNodeWithTag("singbox_add_group_confirm").performClick()
        assertEquals(listOf("add:$name:$url"), events)
    }
}

private fun group(
    id: String,
    name: String,
    order: Int,
    errorCode: String? = null,
    insecure: Boolean = false,
    profiles: List<DesktopSubscriptionProfile> = emptyList(),
    bytesUsed: Long = 0,
    bytesRemaining: Long = 0,
    lastAttemptAt: Long = 0,
) = DesktopSubscriptionGroup(
    id = id,
    name = name,
    url = "https://$id.example/sub",
    allowInsecureTls = insecure,
    lastUpdated = 1_700_000_000_000,
    lastAttemptAt = lastAttemptAt,
    lastRefreshErrorCode = errorCode,
    bytesUsed = bytesUsed,
    bytesRemaining = bytesRemaining,
    expiryDate = 1_800_000_000,
    userOrder = order,
    profiles = profiles,
)

private val stopped = SingboxDesktopConnection.Snapshot(
    state = DesktopVpnController.State.STOPPED,
    operationPending = false,
    disconnecting = false,
    errorMessage = null,
)

private fun profileJson(server: String, port: Int = 10818) = """
    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":$port}],
     "outbounds":[{"type":"vless","server":"$server","server_port":443,
     "uuid":"00000000-0000-4000-8000-000000000000"}]}
""".trimIndent()

private fun profileJsonWithServers(servers: List<String>): String {
    val outbounds = servers.joinToString(",") { server ->
        """{"type":"vless","server":"$server","server_port":443,"uuid":"00000000-0000-4000-8000-000000000000"}"""
    }
    return """
        {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
         "outbounds":[$outbounds]}
    """.trimIndent()
}

private data class Model(
    val profile: SingboxDesktopProfile? = null,
    val profileId: String? = null,
    val savedProfileId: String? = null,
    val importError: String? = null,
    val preferencesError: String? = null,
    val snapshot: SingboxDesktopConnection.Snapshot,
    val subscriptions: List<DesktopSubscriptionGroup> = emptyList(),
    val storeAvailable: Boolean = true,
    val refreshing: String? = null,
    val cancellable: Boolean = false,
    val subscriptionError: String? = null,
    val addSubscriptionError: String? = null,
    val backgroundRefreshError: String? = null,
    val manualImportError: String? = null,
    val manualImportInProgress: Boolean = false,
    val manualImportCommitting: Boolean = false,
    val manualFileImport: Pair<String, String>? = null,
    val manualImportSuccess: Pair<String, String>? = null,
    val anotherSession: Boolean = false,
    val tunStatusKey: String? = null,
    val selectedSubscriptionProfileId: String? = null,
    val chain: List<String> = emptyList(),
    val engineChain: Boolean = false,
    val engineChainAvailable: Boolean = true,
    val manualSaveFailure: Boolean = false,
    val sortByName: Boolean = false,
    val advanced: Boolean = false,
    val probe: SingboxProbePresentation = SingboxProbePresentation(),
    val automaticSelected: Boolean = false,
    val automaticUnavailable: Boolean = false,
    val excluded: Map<String, Set<String>> = emptyMap(),
    val pinned: String? = null,
)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.verifyAddAndRemoveSubscriptions(events: List<String>) {
    addAction("Добавить подписку").performClick()
    singboxNode(hasSetTextAction() and hasText("Название")).performTextReplacement("New")
    singboxNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("https://new.example/sub")
    onNodeWithTag("singbox_add_group_confirm").performClick()
    assertTrue("add:New:https://new.example/sub" in events, events.toString())

    deleteGroup("first").performClick()
    singboxText("Удалить подписку?").assertIsDisplayed()
    singboxText("Отмена").performClick()
    waitForIdle()
    deleteGroup("second").performClick()
    onAllNodesWithText("Удалить").let { nodes ->
        nodes[nodes.fetchSemanticsNodes().size - 1].performClick()
    }
    waitForIdle()
    assertTrue(events.any { it.startsWith("remove:") }, events.toString())
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.verifyTlsRetryAndEditing(events: List<String>) {
    openDetails("second")
    click("Повторить без проверки сертификата")
    singboxText("Отключить проверку TLS?").assertIsDisplayed()
    onNode(hasText("Отмена") and hasAnyAncestor(hasAnyDescendant(hasText("Доверять и повторить"))))
        .performClick()
    waitForIdle()
    click("Повторить без проверки сертификата")
    singboxText("Доверять и повторить").performClick()
    waitForIdle()
    assertTrue("insecure:second" in events)
    closeDetails()

    groupMenuAction("first", "Изменить").performClick()
    singboxNode(hasSetTextAction() and hasText("First")).performTextReplacement("Renamed")
    click("Сохранить подписку")
    assertTrue("edit:first:Renamed:https://first.example/sub" in events, events.toString())
    groupMenuAction("second", "Изменить").performClick()
    onNodeWithText("Отмена").performClick()
    waitForIdle()
}

private fun Model.subscriptionState() = SingboxSubscriptionState(
    subscriptions = subscriptions,
    subscriptionStoreAvailable = storeAvailable,
    refreshingSubscriptionId = refreshing,
    subscriptionError = subscriptionError,
    addSubscriptionError = addSubscriptionError,
    backgroundRefreshError = backgroundRefreshError,
    manualImportError = manualImportError,
    manualImportInProgress = manualImportInProgress,
    anotherSessionActive = anotherSession,
    tunStatusKey = tunStatusKey,
    probe = probe,
)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.render(
    initial: Model,
    events: MutableList<String>,
    width: Int = 900,
): (Model) -> Unit {
    var model by mutableStateOf(initial)
    setContent {
        Box(Modifier.size(width.dp, 1600.dp)) {
            OzeroDesktopTheme {
                SingboxProfileSettingsScreen(
                    advanced = model.advanced,
                    navigation = SingboxNavigationActions(
                        onAdvancedBack = { model = model.copy(advanced = false) },
                        onOpenAdvanced = { model = model.copy(advanced = true) },
                    ),
                    importInputs = SingboxImportInputs(
                        profile = model.profile,
                        profileId = model.profileId,
                        savedProfileId = model.savedProfileId,
                        importError = model.importError,
                        preferencesError = model.preferencesError,
                        manualFileImport = model.manualFileImport,
                        discardManualFileImport = { model = model.copy(manualFileImport = null) },
                        manualImportSuccess = model.manualImportSuccess,
                    ),
                    dns = SingboxDnsSelection(onPresetSelected = { events += "dns:$it" }),
                    connectionSnapshot = model.snapshot,
                    subscriptionState = model.subscriptionState(),
                    subscriptionActions = testSubscriptionActions({ model }, { model = it }, events),
                    selection = SingboxSubscriptionSelection(
                        selectedSubscriptionProfileId = model.selectedSubscriptionProfileId,
                        chainProfileIds = model.chain,
                        byeDpiChainEnabled = model.engineChain,
                        byeDpiChainAvailable = model.engineChainAvailable,
                        onByeDpiChainChange = { events += "engine-chain:$it" },
                        onChainProfileToggle = { id, value -> events += "chain:$id:$value" },
                        onRemoveMissingChainProfile = { id, snapshot ->
                            assertEquals(model.chain, snapshot)
                            events += "missing:$id"
                        },
                        sortSubscriptionProfilesByName = model.sortByName,
                        onSubscriptionProfileSortChanged = { events += "sort:$it" },
                        onSelectSubscriptionProfile = { events += "select:${it.id}" },
                        onSelectAutoGroup = { events += "groupAuto:$it" },
                        excludedCountriesByGroup = model.excluded,
                        pinnedProfileId = model.pinned,
                        onUnpinMissingProfile = { events += "unpin:$it" },
                        onSetExcludedCountries = { group, codes, done ->
                            events += "countries:$group:${codes.sorted().joinToString(",")}"
                            done(true)
                        },
                        onPinProfile = { profile, enabled -> events += "pin:${profile.id}:$enabled" },
                        automaticSelected = model.automaticSelected,
                        automaticUnavailable = model.automaticUnavailable,
                    ),
                    onSelectImportedProfile = { events += "imported:${it.socksPort}" },
                    onImport = {
                        events += "import"
                        true
                    },
                    onSaveSelection = { events += "save" },
                )
            }
        }
    }
    return {
        model = it
        waitForIdle()
    }
}

private fun testSubscriptionActions(
    model: () -> Model,
    update: (Model) -> Unit,
    events: MutableList<String>,
) = SingboxSubscriptionActions(
    onCancelManualImport = {
        if (model().manualImportCommitting) {
            false
        } else {
            if (model().manualImportInProgress) {
                events += "manual-cancel"
            }
            true
        }
    },
    onClearManualImportError = { update(model().copy(manualImportError = null)) },
    onImportManualLinks = { name, links ->
        events.add("manual:$name:$links")
        !model().manualSaveFailure
    },
    onAddSubscription = { name, url ->
        if (url.isBlank()) {
            update(model().copy(addSubscriptionError = "Укажите URL подписки"))
            false
        } else {
            events.add("add:$name:$url")
        }
    },
    onClearAddSubscriptionError = { update(model().copy(addSubscriptionError = null)) },
    onEditSubscription = { id, name, url -> events.add("edit:$id:$name:$url") },
    onRefreshSubscription = { events += "refresh:$it" },
    onRefreshAllSubscriptions = { events += "refreshAll" },
    onCancelRefresh = if (model().cancellable) {
        { events += "cancel:${model().refreshing}" }
    } else {
        null
    },
    onRemoveSubscription = { events += "remove:$it" },
    onMoveSubscription = { id, delta -> events += "move:$id:$delta" },
    onAllowInsecureTlsRetry = { events += "insecure:${it.id}" },
    onDisableInsecureTls = { events += "secure:$it" },
    onToggleAutoUpdate = { id, value -> events += "auto:$id:$value" },
    onProbe = { events += "probe:$it" },
    onStopProbe = { events += "stop" },
)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.click(text: String, index: Int = 0, substring: Boolean = false) {
    val nodes = onAllNodesWithText(text, substring = substring)
    if (index == 0 && nodes.fetchSemanticsNodes().isEmpty()) {
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
            .performScrollToNode(hasText(text, substring = substring))
    }
    val node = onAllNodesWithText(text, substring = substring)[index]
    if (runCatching { node.assertIsDisplayed() }.isFailure) node.performScrollTo()
    node.performClick()
    waitForIdle()
}

/** Screen tests explicitly navigate to virtualized items; dialog/visible targets need no scroll. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.singboxNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
    val node = onNode(matcher)
    if (runCatching { node.assertIsDisplayed() }.isFailure) {
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToNode(matcher)
    }
    return node
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.toggleSingboxGroup(id: String) {
    val header = hasTestTag("singbox-group-toggle-$id")
    singboxNode(header).assertIsEnabled()
    onAllNodes(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(header),
        useUnmergedTree = true,
    )[0].performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.singboxText(text: String, substring: Boolean = false): SemanticsNodeInteraction =
    singboxNode(hasText(text, substring = substring))

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.singboxGroupText(
    groupId: String, text: String, substring: Boolean = false,
): SemanticsNodeInteraction {
    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$groupId")
    return onNode(
        hasText(text, substring = substring) and
            hasAnyAncestor(hasTestTag(DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + groupId))
    )
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.openLocalProfile() {
    onNodeWithTag("singbox_advanced_settings_button").performClick()
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNodeWithText("Локальный профиль").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.closeLocalProfile() {
    onNodeWithText("Отмена").performClick()
    onNodeWithTag("singbox_advanced_back").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.openStatus() {
    onNodeWithTag("singbox_advanced_settings_button").performClick()
    onNodeWithTag("singbox_advanced_more_button").performClick()
    onNodeWithText("Состояние").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.closeStatus() {
    onNodeWithText("Отмена").performClick()
    onNodeWithTag("singbox_advanced_back").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.openAddMenu() {
    onNodeWithTag("singbox_add_button").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.addAction(label: String): SemanticsNodeInteraction {
    openAddMenu()
    return onNodeWithText(label)
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.groupMenuAction(id: String, label: String): SemanticsNodeInteraction {
    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$id")
    onNodeWithTag("singbox-group-menu-$id").performClick()
    return onNodeWithText(label)
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.openDetails(id: String) {
    groupMenuAction(id, "Сведения").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.closeDetails() {
    onNodeWithText("Отмена").performClick()
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.dismissMenu() {
    val roots = onAllNodes(isRoot())
    roots[roots.fetchSemanticsNodes().lastIndex].performKeyInput { pressKey(Key.Escape) }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.refreshGroup(id: String): SemanticsNodeInteraction {
    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$id")
    return onNode(
        hasContentDescription("Обновить") and
            hasAnyAncestor(hasTestTag(DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + id)),
    )
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.deleteGroup(id: String): SemanticsNodeInteraction {
    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$id")
    return onNodeWithTag("singbox_delete_group_$id")
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.toggleSubscriptionFlags(id: String) {
    if (id == "first") {
        openDetails(id)
        onNode(isToggleable() and !hasTestTag("singbox_bye_dpi_chain")).performClick()
        closeDetails()
    }
    groupMenuAction(id, "Отключить автообновление").performClick()
}
