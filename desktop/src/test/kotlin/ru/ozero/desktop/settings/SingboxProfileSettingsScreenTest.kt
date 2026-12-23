package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalTestApi::class)
class SingboxProfileSummaryScreenTest {
    @TempDir
    lateinit var exportDir: Path

    @Test
    fun `profile summary explains what is saved for imported and subscription profiles`() = runComposeUiTest {
        val profile = SingboxDesktopProfile.parse(profileJson("identity.example"))
        var saved by mutableStateOf(false)
        var subscription by mutableStateOf(false)
        var saves = 0
        setContent {
            Box(Modifier.size(900.dp, 1400.dp)) {
                OzeroDesktopTheme {
                    SingboxProfileSummary(
                        profile = profile,
                        selectionSaved = saved,
                        subscriptionProfile = subscription,
                        onSaveSelection = { saves++ },
                    )
                }
            }
        }
        onNodeWithText("Импортированный профиль").assertExists()
        onNodeWithText("При сохранении выбора профиль и ключи будут записаны в приватный файл пользователя.")
            .assertExists()
        onNodeWithText("Сохранить выбранный профиль").assertIsEnabled().performClick()
        assertEquals(1, saves)
        runOnIdle { saved = true }
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        onNodeWithText(
            "Профиль сохранён в приватном файле пользователя.",
        ).assertExists()
        runOnIdle { subscription = true }
        onNodeWithText("Сервер из подписки").assertExists()
        onNodeWithText("Данные этого сервера хранятся в приватном файле подписок.").assertExists()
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
                    subscriptionProfile = true,
                    onSaveSelection = {},
                    chooseExportFile = {
                        dialogs++
                        path.toFile()
                    },
                )
            }
        }
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        onNodeWithText("Выбрать файл").assertExists()
        runOnIdle { visible = b }
        onNodeWithText("Выбрать файл").assertDoesNotExist()
        assertEquals(0, dialogs)
        assertTrue(Files.notExists(path))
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
                        subscriptionProfile = false,
                        onSaveSelection = {},
                        chooseExportFile = { destination },
                    )
                }
            }
        }
        onNodeWithText("И ещё 2").assertExists()
        fun export() {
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
    fun `incomplete profile identity and other sessions never enable saving or importing`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profile = SingboxDesktopProfile.parse(profileJson("identity.example"))
        val initial = Model(profile = profile, savedProfileId = "previous", snapshot = stopped)
        val update = render(initial, events)

        onNodeWithText("Ранее выбранный профиль sing-box недоступен.", substring = true).assertExists()
        onNodeWithText("Сохранить выбранный профиль").assertDoesNotExist()
        update(initial.copy(profileId = "current", anotherSession = true))
        onNodeWithText("Сохранить выбранный профиль").assertIsNotEnabled()
        onNodeWithText("Выбрать другой JSON-профиль").assertIsNotEnabled()
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        update(initial.copy(profileId = "current", savedProfileId = "current"))
        onNodeWithText("Выбор сохранён").assertExists()
        onNodeWithText("Выбрать другой JSON-профиль").assertIsEnabled()
        assertTrue(events.isEmpty())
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

        onNodeWithText("Удалить").performScrollTo().assertIsDisplayed()
        val edit = onNodeWithText("Изменить").fetchSemanticsNode().boundsInRoot
        val remove = onNodeWithText("Удалить").fetchSemanticsNode().boundsInRoot
        assertTrue(remove.top > edit.top)
        click("Alpha node")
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

        onAllNodesWithText("Последняя проверка:", substring = true).assertCountEquals(2)
        onNodeWithText("успешно", substring = true).assertExists()
        onNodeWithText("ошибка", substring = true).assertExists()
        onNodeWithText("Показаны данные предыдущей загрузки: обновить серверы не удалось.").assertExists()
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

        onNodeWithText("Истекло время ожидания ответа подписки.").assertExists()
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

        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        onNodeWithText("Обновить все").assertIsNotEnabled()
        onNodeWithText("Повторить без проверки сертификата").assertIsNotEnabled()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped, subscriptions = listOf(subscription), refreshing = "secure-source"))
        onNodeWithText("Обновление…").assertExists()
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Повторить без проверки сертификата").assertIsNotEnabled()

        update(Model(snapshot = stopped, subscriptions = listOf(subscription)))
        click("Изменить")
        onNode(hasSetTextAction() and hasText("https://secure-source.example/sub"))
            .performTextReplacement(" ")
        onNodeWithText("Сохранить подписку").assertIsNotEnabled()
        assertTrue(events.none { it.startsWith("edit:") }, events.toString())

        onNode(hasSetTextAction() and hasText(" "))
            .performTextReplacement("https://secure-source.example/sub")
        onNodeWithText("Сохранить подписку").assertIsEnabled()
        click("Сохранить подписку")
        assertTrue("edit:secure-source:Secure source:https://secure-source.example/sub" in events, events.toString())

        click("Повторить без проверки сертификата")
        onNodeWithText("Отключить проверку TLS?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        assertTrue(events.none { it.startsWith("insecure:") }, events.toString())

        click("Повторить без проверки сертификата")
        onNodeWithText("Доверять и повторить").performClick()
        waitForIdle()
        assertTrue("insecure:secure-source" in events, events.toString())
    }

    @Test
    fun `TLS confirmation waits for disconnect and other sessions to finish`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Source", 0, errorCode = "tls_certificate")
        val initial = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(initial, events)
        click("Повторить без проверки сертификата")
        val confirm = "Доверять и повторить"
        val stopping = stopped.copy(state = DesktopVpnController.State.STOPPING, disconnecting = true)
        update(initial.copy(snapshot = stopping))
        onNodeWithText(confirm).assertIsNotEnabled()
        update(initial.copy(anotherSession = true))
        onNodeWithText(confirm).assertIsNotEnabled()
        assertTrue(events.isEmpty())
        update(initial)
        onNodeWithText(confirm).assertIsEnabled().performClick()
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
        click("Повторить без проверки сертификата")
        onNodeWithText(confirm).assertIsEnabled()
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithText(confirm).assertIsNotEnabled()
        update(initial.copy(storeAvailable = false))
        onNodeWithText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(url = "https://changed.example/sub"))))
        onNodeWithText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(lastRefreshErrorCode = null))))
        onNodeWithText(confirm).assertIsNotEnabled()
        update(initial.copy(subscriptions = emptyList()))
        onNodeWithText(confirm).assertIsNotEnabled()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        onNodeWithText(confirm).assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `cached subscription profile keeps its origin and route summary after refresh failure`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val sourceJson = profileJsonWithServers((1..6).map { "node-$it.example" })
        val profile = SingboxDesktopProfile.parse(sourceJson)
        val subscriptionProfile = DesktopSubscriptionProfile("cached-profile", "Cached profile", sourceJson)
        val cachedSource = group(
            id = "cached-source",
            name = "Cached source",
            order = 0,
            errorCode = "timeout",
            profiles = listOf(subscriptionProfile),
            lastAttemptAt = 1_700_000_120_000,
        )

        render(
            Model(
                profile = profile,
                profileId = subscriptionProfile.id,
                savedProfileId = subscriptionProfile.id,
                snapshot = stopped,
                subscriptions = listOf(cachedSource),
            ),
            events,
        )

        onNodeWithText("Сервер из подписки").assertIsDisplayed()
        onNodeWithText("Данные этого сервера хранятся в приватном файле подписок.")
            .assertExists()
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        onNodeWithText("Серверов маршрута: 6").assertExists()
        (1..5).forEach { onNodeWithText("node-$it.example").assertExists() }
        onNodeWithText("И ещё 1").assertExists()
        onNodeWithText("Показаны данные предыдущей загрузки: обновить серверы не удалось.")
            .assertExists()
        onNodeWithText("Истекло время ожидания ответа подписки.").assertExists()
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
        onNodeWithText(expected).assertExists()
        onNodeWithText("Срок подписки не указан.").assertExists()
        onNodeWithText("Other source").assertExists()
        onNodeWithText("Подписка до: ${java.time.Instant.ofEpochSecond(expiryDate)}").assertDoesNotExist()
    }
}

@OptIn(ExperimentalTestApi::class)
class SingboxSubscriptionSettingsScreenTest {
    @Test
    fun `subscriptions can be added, edited, refreshed, reordered, removed, and chained`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val nodeA = DesktopSubscriptionProfile("node-a", "Zulu node", profileJson("a.example"))
        val nodeB = DesktopSubscriptionProfile("node-b", "Alpha node", profileJson("b.example"))
        val selected = SingboxDesktopProfile.parse(nodeA.profileJson)
        val update = render(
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

        onNodeWithText("Настройки не сохранены").assertIsDisplayed()
        onNodeWithText("Сервер из подписки").assertExists()
        onNodeWithText("Выбор сохранён").assertExists()
        onNodeWithText("Ошибка хранилища подписок").assertExists()
        onNodeWithText("Истекло время ожидания ответа подписки.").assertExists()
        onNodeWithText("Не удалось проверить TLS-сертификат подписки.").assertExists()
        onNodeWithText("осталось 9 МБ", substring = true).assertExists()
        onNodeWithText("использовано 5 МБ", substring = true).assertExists()
        onNodeWithText("Узел 1").assertExists()
        onNodeWithText("Zulu node").assertIsSelected().assertIsNotEnabled()
        onNodeWithText("Alpha node").assertIsNotSelected().assertIsEnabled()

        click("Выбрать другой JSON-профиль")
        click("Обновить все")
        click("Обновить", index = 0)
        onAllNodesWithText("↑")[0].assertIsNotEnabled()
        onAllNodesWithText("↓")[1].assertIsNotEnabled()
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        click("↓", index = 0)
        click("↑", index = 1)
        click("Выбрать", index = 0)
        click("Узел 1")
        assertTrue(
            events.containsAll(
                listOf("import", "refreshAll", "refresh:first", "move:first:1", "move:second:-1"),
            ),
            events.toString(),
        )
        assertTrue(events.any { it.startsWith("select:") })
        assertTrue("chain:node-b:false" in events, events.toString())

        val toggles = onAllNodes(isToggleable())
        repeat(toggles.fetchSemanticsNodes().size) { index ->
            toggles[index].performScrollTo()
            toggles[index].performClick()
            waitForIdle()
        }
        assertTrue("sort:true" in events, events.toString())
        assertTrue("secure:first" in events, events.toString())
        assertTrue(events.any { it.startsWith("auto:") }, events.toString())

        click("Повторить без проверки сертификата")
        onNodeWithText("Отключить проверку TLS?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        click("Повторить без проверки сертификата")
        onNodeWithText("Доверять и повторить").performClick()
        waitForIdle()
        assertTrue("insecure:second" in events)

        click("Изменить", index = 0)
        onNode(hasSetTextAction() and hasText("First")).performTextReplacement("Renamed")
        click("Сохранить подписку")
        assertTrue("edit:first:Renamed:https://first.example/sub" in events, events.toString())
        click("Изменить", index = 1)
        click("Отменить изменение")

        onNode(hasSetTextAction() and hasText("Название")).performTextReplacement("New")
        onNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("https://new.example/sub")
        click("Добавить подписку")
        assertTrue("add:New:https://new.example/sub" in events, events.toString())

        click("Удалить", index = 0)
        onNodeWithText("Удалить подписку?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        click("Удалить", index = 1)
        onAllNodesWithText("Удалить").let { nodes ->
            nodes[nodes.fetchSemanticsNodes().size - 1].performClick()
        }
        waitForIdle()
        assertTrue(events.any { it.startsWith("remove:") }, events.toString())

        click("Экспортировать JSON-профиль")
        onNodeWithText("Экспортировать профиль sing-box?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        waitForIdle()

        update(
            Model(
                snapshot = stopped,
                subscriptions = listOf(group("first", "First", 0, errorCode = "unknown")),
                refreshing = ALL_SUBSCRIPTIONS_REFRESH_ID,
            ),
        )
        onNodeWithText("Обновляются все подписки…").assertExists()
        onNodeWithText("Обновление подписок…").assertExists()
        onNodeWithText("Не удалось обновить подписку.").assertExists()
        onNodeWithText("Для цепочки сначала выберите основной профиль из подписки.").assertExists()

        update(Model(snapshot = stopped, subscriptions = listOf(group("first", "First", 0)), refreshing = "first"))
        onNodeWithText("Обновление…").assertExists()
        update(Model(snapshot = stopped, refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithText("Выполняется автообновление подписок…").assertExists()
    }

    @Test
    fun `manual profile states and share-link import are rendered`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val manual = SingboxDesktopProfile.parse(profileJson("manual.example", port = 10820))
        val update = render(Model(snapshot = stopped), events)

        onNodeWithText("Поддерживается sing-box с локальным SOCKS-входом на 127.0.0.1.").assertExists()
        onNodeWithText("Подписок пока нет", substring = true).assertExists()
        onNodeWithText("Импортировать JSON-профиль").assertIsEnabled()

        onNode(hasSetTextAction() and hasText("Ссылки серверов")).performTextReplacement("not a link")
        click("Разобрать ссылки")
        onAllNodesWithText("Выбрать").assertCountEquals(0)

        onNode(hasSetTextAction() and hasText("Ссылки серверов")).performTextReplacement(
            "trojan://p@trojan.example:443#Trojan",
        )
        click("Разобрать ссылки")
        onNodeWithText("Trojan").assertExists()
        click("Выбрать")
        assertEquals(1, events.count { it.startsWith("imported:") })

        update(Model(profile = manual, profileId = "manual", importError = "Неверный JSON", snapshot = stopped))
        onNodeWithText("Импортированный профиль").assertExists()
        onNodeWithText("127.0.0.1:10820").assertExists()
        onNodeWithText("Неверный JSON").assertExists()
        click("Сохранить выбранный профиль")
        assertTrue("save" in events, events.toString())

        update(Model(savedProfileId = "gone", snapshot = stopped))
        onNodeWithText("Ранее выбранный профиль sing-box недоступен.", substring = true).assertExists()

        update(Model(snapshot = stopped.copy(state = DesktopVpnController.State.ACTIVE_UNVERIFIED)))
        onNodeWithText("Импортировать JSON-профиль").assertIsNotEnabled()
        update(Model(snapshot = stopped, anotherSession = true))
        onNodeWithText("Импортировать JSON-профиль").assertIsNotEnabled()
    }

    @Test
    fun `disconnecting session disables manual import and share-link parsing`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(
            Model(
                snapshot = stopped.copy(state = DesktopVpnController.State.STOPPING, disconnecting = true),
            ),
            events,
        )

        onNodeWithText("Импортировать JSON-профиль").assertIsNotEnabled()
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        onNodeWithText("Ссылки серверов").assertIsNotEnabled()
        onNodeWithText("Разобрать ссылки").assertIsNotEnabled()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped.copy(disconnecting = true)))
        onNodeWithText("Импортировать JSON-профиль").assertIsNotEnabled()
        onNodeWithText("Ссылки серверов").assertIsNotEnabled()

        update(Model(snapshot = stopped))
        onNodeWithText("Импортировать JSON-профиль").assertIsEnabled()
        onNodeWithText("Ссылки серверов").assertIsEnabled()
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
        val update = render(
            Model(
                snapshot = stopped.copy(operationPending = true),
                subscriptions = errorGroups,
            ),
            events,
        )

        onNodeWithText("Импортировать JSON-профиль").assertIsNotEnabled()
        onNodeWithText("Разобрать ссылки").assertIsNotEnabled()
        onNodeWithText("Не удалось найти сервер подписки.").assertExists()
        onNodeWithText("Сервер подписки вернул ошибку HTTP.").assertExists()
        onNodeWithText("В подписке не найдены поддерживаемые серверы.").assertExists()
        onNodeWithText("Ответ подписки превышает допустимый размер.").assertExists()
        onNodeWithText("URL подписки некорректен.").assertExists()
        onNodeWithText("Не удалось обновить подписку.").assertExists()
        onNodeWithText("Источник подписки", substring = true).assertExists()
        assertTrue(events.isEmpty(), events.toString())

        update(Model(snapshot = stopped, subscriptions = errorGroups))
        onNodeWithText("Импортировать JSON-профиль").assertIsEnabled()
        click("Обновить", index = 0)
        assertTrue("refresh:error-0" in events, events.toString())
    }

    @Test
    fun `mixed import removes stale choices on failure and recovers after correction`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val update = render(Model(snapshot = stopped), events)
        val link = "trojan://p@edge.example:443#Primary"
        val unsupported = "vless://00000000-0000-4000-8000-000000000000@other.example:443?" +
            "encryption=none&security=tls&sni=other.example&type=splithttp#Other"
        fun parse(text: String) {
            onNode(hasSetTextAction() and hasText("Ссылки серверов")).performTextReplacement(text)
            click("Разобрать ссылки")
        }

        parse("$link\n$unsupported")
        onNodeWithText("Primary").assertExists()
        onNodeWithText("Пропущено серверов, не поддерживаемых desktop-версией sing-box: 1.").assertExists()
        onNodeWithText("Разобрать ссылки").assertIsNotEnabled()
        update(Model(snapshot = stopped, anotherSession = true))
        onNodeWithText("Выбрать").assertIsNotEnabled()
        update(Model(snapshot = stopped))
        onNode(hasSetTextAction() and hasText("Ссылки серверов")).performTextReplacement(unsupported)
        onNodeWithText("Primary").assertDoesNotExist()
        onNodeWithText("Выбрать").assertDoesNotExist()
        onNodeWithText("Пропущено серверов", substring = true).assertDoesNotExist()
        click("Разобрать ссылки")
        onNodeWithText("Не найдены серверы, поддерживаемые desktop-версией sing-box.").assertExists()
        onNodeWithText("Пропущено серверов", substring = true).assertDoesNotExist()
        onNodeWithText("Primary").assertDoesNotExist()
        onNodeWithText("Выбрать").assertDoesNotExist()
        parse(link)
        onNodeWithText("Не найдены серверы", substring = true).assertDoesNotExist()
        click("Выбрать")
        onNodeWithText("Primary").assertDoesNotExist()
        assertTrue(events.single().startsWith("imported:"))
    }

    @Test
    fun `saved selection and cancelled export keep profile and subscription form intact`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val profile = SingboxDesktopProfile.parse(profileJson("saved.example"))
        render(Model(profile = profile, profileId = "saved", savedProfileId = "saved", snapshot = stopped), events)
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("Название")).performTextReplacement(" Personal ")
        onNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("   ")
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        click("Экспортировать JSON-профиль")
        onNodeWithText("JSON-файл содержит адреса серверов", substring = true).assertExists()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        onNodeWithText("Выбрать файл").assertDoesNotExist()
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        assertTrue(events.isEmpty())
        onNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement(" https://sub.example/feed ")
        click("Добавить подписку")
        assertEquals(listOf("add:Personal:https://sub.example/feed"), events)
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
    }

    @Test
    fun `remove confirmation follows store availability and a disappearing subscription`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Personal", 0, errorCode = "tls_certificate", insecure = true)
        val model = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(model, events)
        onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
        click("Удалить")
        onNodeWithText("Удалить подписку?").assertExists()
        update(model.copy(storeAvailable = false))
        onAllNodesWithText("Удалить")[1].assertIsNotEnabled()
        update(model.copy(subscriptions = emptyList()))
        onNodeWithText("Источник больше не доступен.").assertExists()
        onNodeWithText("Удалить").assertIsNotEnabled()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        update(model)
        onNodeWithText("Удалить подписку?").assertDoesNotExist()
        onNodeWithText("Удалить").assertIsEnabled()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `subscription editing cannot overwrite a replaced or removed source`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val source = group("one", "Personal", 0)
        val initial = Model(snapshot = stopped, subscriptions = listOf(source))
        val update = render(initial, events)
        click("Изменить")
        onNodeWithText("Сохранить подписку").assertIsEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(url = "https://changed.example/sub"))))
        onNodeWithText("Сохранить подписку").assertIsNotEnabled()
        onNodeWithText("Подписка изменилась или удалена. Отмените изменение и откройте источник заново.")
            .assertExists()
        update(initial.copy(subscriptions = emptyList()))
        onNodeWithText("Сохранить подписку").assertIsNotEnabled()
        update(initial.copy(subscriptions = listOf(source.copy(lastUpdated = 42))))
        onNodeWithText("Сохранить подписку").assertIsEnabled()
        click("Отменить изменение")
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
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
        val add = "Добавить в цепочку"
        onAllNodesWithText(add).assertCountEquals(3)
        repeat(3) { onAllNodesWithText(add)[it].assertIsNotEnabled() }
        click("Beta")
        val selected = initial.copy(selectedSubscriptionProfileId = "Beta")
        update(selected)
        onNodeWithText("Beta").assertIsSelected().assertIsNotEnabled()
        onAllNodesWithText(add)[1].assertIsNotEnabled()
        click(add, 2)
        val chained = selected.copy(chain = listOf("Gamma", "Alpha"))
        update(chained)
        onNodeWithText("Узел 2").assertIsEnabled()
        listOf(
            chained.copy(storeAvailable = false),
            chained.copy(anotherSession = true),
            chained.copy(refreshing = "source"),
            chained.copy(snapshot = stopped.copy(operationPending = true)),
        ).forEach { busy ->
            update(busy)
            onNodeWithText("Узел 1").assertIsNotEnabled()
            onNodeWithText("Alpha").assertIsNotEnabled()
            onNodeWithText("↑").assertIsNotEnabled()
            onNodeWithText("↓").assertIsNotEnabled()
        }
        update(chained.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithText("Alpha").assertIsEnabled()
        onNodeWithText("Beta").assertIsSelected().assertIsNotEnabled()
        onNodeWithText("Узел 1").assertIsNotEnabled()
        onNodeWithText("↑").assertIsNotEnabled()
        update(chained)
        click("Узел 2")
        assertEquals(listOf("select:Beta", "chain:Gamma:true", "chain:Alpha:false"), events)
    }

    @Test
    fun `TLS failure on an already trusted source does not prompt again and removal follows its id`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            val first = group("first", "First", 0)
            val second = group("second", "Second", 1, errorCode = "tls_certificate", insecure = true)
            val initial = Model(snapshot = stopped, subscriptions = listOf(first, second))
            val update = render(initial, events)
            onNodeWithText("Не проверять сертификат TLS").assertExists()
            onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
            click("Удалить", index = 1)
            onNodeWithText("источник «Second»", substring = true).assertExists()
            val renamed = second.copy(name = "Updated", userOrder = 0)
            update(initial.copy(subscriptions = listOf(renamed, first.copy(userOrder = 1))))
            onNodeWithText("источник «Updated»", substring = true).assertExists()
            val confirmations = onAllNodesWithText("Удалить")
            confirmations[confirmations.fetchSemanticsNodes().lastIndex].performClick()
            waitForIdle()
            assertEquals(listOf("remove:second"), events)
        }

    @Test
    fun `source editor truncates pasted values and keeps its draft across refresh`() = runComposeUiTest {
        val events = mutableListOf<String>()
        val initial = Model(snapshot = stopped)
        val update = render(initial, events)
        val name = "Я".repeat(128)
        val prefix = "https://example.org/"
        val url = prefix + "x".repeat(4096 - prefix.length)
        onNode(hasSetTextAction() and hasText("Название")).performTextReplacement(name + "extra")
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement(url + "extra")
        update(initial.copy(refreshing = AUTO_SUBSCRIPTIONS_REFRESH_ID))
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
        onNodeWithText("Название").assertIsNotEnabled()
        onNodeWithText("URL подписки").assertIsNotEnabled()
        update(initial)
        onNode(hasSetTextAction() and hasText(name)).assertIsEnabled()
        onNode(hasSetTextAction() and hasText(url)).assertIsEnabled()
        click("Добавить подписку")
        assertEquals(listOf("add:$name:$url"), events)
        onNodeWithText("Добавить подписку").assertIsNotEnabled()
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
    val subscriptionError: String? = null,
    val anotherSession: Boolean = false,
    val selectedSubscriptionProfileId: String? = null,
    val chain: List<String> = emptyList(),
    val sortByName: Boolean = false,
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
                    profile = model.profile,
                    profileId = model.profileId,
                    savedProfileId = model.savedProfileId,
                    importError = model.importError,
                    preferencesError = model.preferencesError,
                    connectionSnapshot = model.snapshot,
                    subscriptionState = SingboxSubscriptionState(
                        subscriptions = model.subscriptions,
                        subscriptionStoreAvailable = model.storeAvailable,
                        refreshingSubscriptionId = model.refreshing,
                        subscriptionError = model.subscriptionError,
                        anotherSessionActive = model.anotherSession,
                    ),
                    subscriptionActions = SingboxSubscriptionActions(
                        onAddSubscription = { name, url -> events.add("add:$name:$url") },
                        onEditSubscription = { id, name, url -> events.add("edit:$id:$name:$url") },
                        onRefreshSubscription = { events += "refresh:$it" },
                        onRefreshAllSubscriptions = { events += "refreshAll" },
                        onRemoveSubscription = { events += "remove:$it" },
                        onMoveSubscription = { id, delta -> events += "move:$id:$delta" },
                        onAllowInsecureTlsRetry = { events += "insecure:${it.id}" },
                        onDisableInsecureTls = { events += "secure:$it" },
                        onToggleAutoUpdate = { id, value -> events += "auto:$id:$value" },
                    ),
                    selection = SingboxSubscriptionSelection(
                        selectedSubscriptionProfileId = model.selectedSubscriptionProfileId,
                        chainProfileIds = model.chain,
                        onChainProfileToggle = { id, value -> events += "chain:$id:$value" },
                        sortSubscriptionProfilesByName = model.sortByName,
                        onSubscriptionProfileSortChanged = { events += "sort:$it" },
                        onSelectSubscriptionProfile = { events += "select:${it.id}" },
                    ),
                    onSelectImportedProfile = { events += "imported:${it.socksPort}" },
                    onImport = { events += "import" },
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

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.click(text: String, index: Int = 0, substring: Boolean = false) {
    val node = onAllNodesWithText(text, substring = substring)[index]
    node.performScrollTo()
    node.performClick()
    waitForIdle()
}
