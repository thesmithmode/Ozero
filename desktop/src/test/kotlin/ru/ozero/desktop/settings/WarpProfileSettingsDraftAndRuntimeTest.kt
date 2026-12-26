package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport

@OptIn(ExperimentalTestApi::class)
internal class WarpProfileSettingsDraftAndRuntimeTest : WarpProfileSettingsScreenTestFixture() {
    @Test
    fun `connection failure is not duplicated as a profile error`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = false)
        render(
            State(
                listOf(profile),
                "only",
                stopped.copy(
                    state = DesktopWarpConnection.State.FAILED,
                    errorMessage = "The WARP peer did not complete a handshake",
                ),
                importError = "The WARP peer did not complete a handshake",
            ),
            calls,
        )

        assertEquals(
            1,
            onAllNodesWithText("The WARP peer did not complete a handshake").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `failed runtime with a lingering session requires cleanup and locks profile management`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = false)
        render(
            State(
                listOf(profile),
                "only",
                stopped.copy(
                    state = DesktopWarpConnection.State.FAILED,
                    sessionPresent = true,
                    errorMessage = "Не удалось остановить интерфейс",
                ),
            ),
            calls,
        )

        onNodeWithText("Состояние: требуется очистка").assertDoesNotExist()
        onNodeWithText("Не удалось остановить интерфейс").assertIsDisplayed()
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithText("Отключить").assertDoesNotExist()
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Создать копию").assertIsNotEnabled()
        assertEquals(emptyList<String>(), calls.events)
    }

    @Test
    fun `registration without progress details uses indeterminate feedback and can be cancelled`() = runComposeUiTest {
        val calls = Calls()
        render(
            State(
                emptyList(),
                null,
                stopped,
                registering = true,
                progress = null,
                current = 0,
                total = 0,
            ),
            calls,
        )

        onNodeWithText("Получаем конфиг WARP с зеркал… (до 90 секунд)").assertIsDisplayed()
        click("Отменить генерацию")
        assertEquals(listOf("cancel"), calls.events)
    }

    @Test
    fun `draft survives a pending operation and preserves individual peer and interface fields`() = runComposeUiTest {
        val calls = Calls()
        val initial = State(listOf(slot("a", "Travel", ipv6 = false)), "a", stopped)
        val update = render(initial, calls)
        click("Изменить")
        onNode(hasSetTextAction() and hasText("Travel")).performTextReplacement("   ")
        onNodeWithText("Сохранить").assertIsNotEnabled()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        click("Изменить")
        val fields = mapOf(
            "name" to "Mobile", "priv" to "private", "pub" to "public", "addr4" to "192.0.2.1/32",
            "addr6" to "2001:db8::1/128", "dns" to "192.0.2.53", "endpoint" to "192.0.2.2:443",
            "peer_pub" to "peer", "keepalive" to "22", "jc" to "3", "jmin" to "10", "jmax" to "50",
            "s1" to "7", "s2" to "9", "h1" to "11", "h2" to "12", "h3" to "13", "h4" to "14",
        )
        fields.forEach { (tag, value) ->
            onNodeWithTag("warp_edit_$tag").performSemanticsAction(SemanticsActions.SetText) { setText ->
                assertTrue(setText(AnnotatedString(value)))
            }
        }
        update(initial.copy(snapshot = stopped.copy(operationPending = true)))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        assertTrue(calls.edits.isEmpty())
        update(initial)
        calls.acceptEdit = true
        onNodeWithText("Сохранить").assertIsEnabled().performClick()
        waitForIdle()
        with(calls.edits.single()) {
            assertEquals("a", slotId)
            assertEquals(
                fields.values.toList(),
                listOf(
                    name, privateKey, publicKey, addressV4, addressV6, dns, endpoint, peerPublicKey, keepalive,
                    jc, jmin, jmax, s1, s2, h1, h2, h3, h4,
                ),
            )
        }
    }

    @Test
    fun `unavailable runtime omits connection status and tunnel profile`() = runComposeUiTest {
        val calls = Calls()
        val runtime = DesktopWarpRuntimeSupport(
            DesktopWarpRuntimeState.CHECKING,
            DesktopWarpPlatform.LINUX_X64,
            emptyList(),
            "Проверка компонентов",
        )
        val profile = slot("only", "Only WARP", ipv6 = false)
        val initial = State(listOf(profile), "only", stopped, runtime = runtime)
        val update = render(initial, calls)
        onNodeWithText("Проверка компонентов").assertExists()
        onNodeWithText("Состояние: отключён").assertDoesNotExist()
        onNodeWithText("Состояние: требуется очистка").assertDoesNotExist()
        update(
            initial.copy(
                snapshot = stopped.copy(
                    state = DesktopWarpConnection.State.VERIFIED,
                    activeProfileName = "Only WARP",
                    peerHandshakeConfirmed = true,
                    sessionPresent = true,
                ),
            ),
        )
        onNodeWithText("Состояние:", substring = true).assertDoesNotExist()
        onNodeWithText("Профиль туннеля:", substring = true).assertDoesNotExist()
        assertEquals(emptyList<String>(), calls.events)
    }

    @Test
    fun `unavailable runtime retains cleanup warning and connection error`() = runComposeUiTest {
        val calls = Calls()
        val runtime = DesktopWarpRuntimeSupport(
            DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
            DesktopWarpPlatform.LINUX_X64,
            listOf("Компонент недоступен"),
            "Компонент недоступен",
        )
        val profile = slot("only", "Only WARP", ipv6 = false)
        val initial = State(
            listOf(profile),
            "only",
            stopped.copy(
                state = DesktopWarpConnection.State.FAILED,
                sessionPresent = true,
                activeProfileName = "Only WARP",
                errorMessage = "Не удалось остановить интерфейс",
            ),
            runtime = runtime,
        )
        val update = render(initial, calls)
        onNodeWithText("Состояние: требуется очистка").assertExists()
        onNodeWithText("Не удалось остановить интерфейс").assertExists()
        onNodeWithText("• Компонент недоступен").assertExists()
        onNodeWithText("Профиль туннеля:", substring = true).assertDoesNotExist()
        onNodeWithText("Изменить").assertIsNotEnabled()
        update(initial.copy(snapshot = initial.snapshot.copy(sessionPresent = false)))
        onNodeWithText("Состояние: требуется очистка").assertDoesNotExist()
        onNodeWithText("Не удалось остановить интерфейс").assertExists()
        assertEquals(emptyList<String>(), calls.events)
    }

    @Test
    fun `runtime discovery changes connection availability without blocking file import`() = runComposeUiTest {
        val calls = Calls()
        val runtime = DesktopWarpRuntimeSupport(
            DesktopWarpRuntimeState.CHECKING,
            DesktopWarpPlatform.LINUX_X64,
            emptyList(),
            "Проверка компонентов",
        )
        val initial = State(listOf(slot("a", "Travel", false)), "missing", stopped, runtime = runtime)
        val update = render(initial, calls)
        onNodeWithText("Проверка компонентов").assertExists()
        onNodeWithText("Платформа: Linux x64").assertExists()
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithTag("warp_import_button").assertIsEnabled()
        val unsupported = runtime.copy(
            state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
            platform = DesktopWarpPlatform.UNSUPPORTED,
            missingRequirements = listOf("Компонент недоступен", "Нужна другая платформа"),
        )
        update(initial.copy(runtime = unsupported))
        onNodeWithText("Проверка компонентов").assertDoesNotExist()
        onNodeWithText("Платформа: неподдерживаемая платформа").assertExists()
        unsupported.missingRequirements.forEach { onNodeWithText("• $it").assertExists() }
        onNodeWithText("Подключить").assertDoesNotExist()
        click("Импорт из файла .conf")
        val ready = runtime.copy(state = DesktopWarpRuntimeState.CONNECT_READY)
        update(initial.copy(runtime = ready))
        onNodeWithText("Что потребуется для подключения:").assertDoesNotExist()
        onNodeWithText("Подключить").assertDoesNotExist()
        assertEquals(listOf("import"), calls.events)
    }

    @Test
    fun `cancelling a failed edit discards its draft and error before reopening another slot`() = runComposeUiTest {
        val calls = Calls()
        val profiles = listOf(slot("a", "Home", false), slot("b", "Travel", true))
        render(State(profiles, "a", stopped), calls)
        click("Изменить")
        onNodeWithTag("warp_edit_name").performTextReplacement("Unsaved")
        onNodeWithText("Сохранить").performClick()
        val message = "Проверьте значения и сохранение профиля."
        onNodeWithText(message).assertExists()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        click("Изменить", 1)
        onNodeWithText(message).assertDoesNotExist()
        onNode(hasSetTextAction() and hasText("Travel")).assertExists()
        calls.acceptEdit = true
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        assertEquals(listOf("a" to "Unsaved", "b" to "Travel"), calls.edits.map { it.slotId to it.name })
        assertTrue(calls.events.isEmpty())
    }

    @Test
    fun `cooldown rounds up at minute boundaries and unlocks generation without affecting import`() = runComposeUiTest {
        val calls = Calls()
        val initial = State(emptyList(), null, stopped, cooldownMs = 60_001L)
        val update = render(initial, calls)
        listOf(60_001L to "01:01", 60_000L to "01:00", 1L to "00:01").forEach { (ms, label) ->
            update(initial.copy(cooldownMs = ms))
            onNodeWithText("Следующая генерация через $label").assertExists()
            onNodeWithTag("warp_generate_button").assertIsNotEnabled()
            onNodeWithTag("warp_import_button_empty").assertIsEnabled()
        }
        update(initial.copy(cooldownMs = 0))
        onNodeWithText("Следующая генерация", substring = true).assertDoesNotExist()
        click("Сгенерировать")
        assertEquals(listOf("generate"), calls.events)
    }
}
