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
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        onNodeWithText("Создать копию").assertDoesNotExist()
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
        warpProfileAction("Travel", edit = true).performClick()
        onNode(hasSetTextAction() and hasText("Travel")).performTextReplacement("   ")
        onNodeWithText("Сохранить").assertIsNotEnabled()
        onNodeWithTag("warp_edit_back").assertIsDisplayed().performClick()
        waitForIdle()
        warpProfileAction("Travel", edit = true).performClick()
        onNode(hasSetTextAction() and hasText("Travel")).assertIsDisplayed()
        assertTrue(calls.edits.isEmpty())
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
    fun `connection changes do not add status or tunnel profile controls to settings`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = false)
        val initial = State(listOf(profile), "only", stopped)
        val update = render(initial, calls)
        onNodeWithText("Состояние: отключён").assertDoesNotExist()
        warpProfileAction(profile.name, edit = true).assertIsEnabled()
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
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        assertEquals(emptyList<String>(), calls.events)
    }

    @Test
    fun `failed session preserves connection error and unlocks editing after cleanup`() = runComposeUiTest {
        val calls = Calls()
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
        )
        val update = render(initial, calls)
        onNodeWithText("Состояние: требуется очистка").assertDoesNotExist()
        onNodeWithText("Не удалось остановить интерфейс").assertExists()
        onNodeWithText("Профиль туннеля:", substring = true).assertDoesNotExist()
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        update(initial.copy(snapshot = initial.snapshot.copy(sessionPresent = false)))
        onNodeWithText("Не удалось остановить интерфейс").assertExists()
        warpProfileAction(profile.name, edit = true).assertIsEnabled()
        assertEquals(emptyList<String>(), calls.events)
    }

    @Test
    fun `pending connection locks file import until operation completes`() = runComposeUiTest {
        val calls = Calls()
        val initial = State(listOf(slot("a", "Travel", false)), "missing", stopped)
        val update = render(initial, calls)
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithTag("warp_import_button").assertIsEnabled()
        update(initial.copy(snapshot = stopped.copy(operationPending = true)))
        onNodeWithTag("warp_import_button").assertIsNotEnabled()
        assertEquals(emptyList<String>(), calls.events)
        update(initial)
        onNodeWithTag("warp_import_button").assertIsEnabled().performClick()
        assertEquals(listOf("import"), calls.events)
    }

    @Test
    fun `cancelling a failed edit discards its draft and error before reopening another slot`() = runComposeUiTest {
        val calls = Calls()
        val profiles = listOf(slot("a", "Home", false), slot("b", "Travel", true))
        render(State(profiles, "a", stopped), calls)
        warpProfileAction("Home", edit = true).performClick()
        onNodeWithTag("warp_edit_name").performTextReplacement("Unsaved")
        onNodeWithText("Сохранить").performClick()
        val message = "Проверьте значения и сохранение профиля."
        onNodeWithText(message).assertExists()
        onNodeWithTag("warp_edit_back").assertIsDisplayed().performClick()
        waitForIdle()
        warpProfileAction("Travel", edit = true).performClick()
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
