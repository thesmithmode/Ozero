package ru.ozero.desktop.settings

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.enginewarp.DnsPresets

@OptIn(ExperimentalTestApi::class)
internal class WarpProfileSettingsScreenTest : WarpProfileSettingsScreenTestFixture() {
    @Test
    fun `extra generation and copy actions are unavailable`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("home", "Home", ipv6 = false)
        render(State(listOf(profile), profile.id, stopped), calls)
        onNodeWithTag("warp_generate_button").assertIsEnabled()
        onNodeWithTag("warp_generate_cyberportal_button").assertDoesNotExist()
        onNodeWithTag("warp_cyberportal_consent_dialog").assertDoesNotExist()
        onNodeWithText("Создать копию").assertDoesNotExist()
        assertTrue(calls.events.isEmpty())
        onNodeWithTag("warp_generate_button").performClick()
        assertEquals(listOf("generate"), calls.events)
        onNodeWithTag("warp_import_button").performClick()
        assertEquals(listOf("generate", "import"), calls.events)
    }

    @Test
    fun `import errors remain visible alongside runtime errors`() = runComposeUiTest {
        val initial = State(
            listOf(slot("home", "Home", ipv6 = false)),
            "home",
            stopped.copy(errorMessage = "Runtime failed"),
            importError = "Import failed",
        )
        val update = render(initial, Calls())
        onNodeWithText("Runtime failed\nImport failed").assertExists()
        update(initial.copy(profiles = emptyList()))
        onNodeWithText("Runtime failed\nImport failed").assertExists()
        update(initial.copy(importError = "Runtime failed"))
        onAllNodesWithText("Runtime failed").assertCountEquals(1)
    }

    @Test
    fun `active and failed sessions lock profile edits without duplicate connection controls`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("home", "Home", ipv6 = false)
        val initial = State(listOf(profile), profile.id, stopped)
        val update = render(initial, calls)

        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithText("Отключить").assertDoesNotExist()
        warpProfileAction(profile.name, edit = true).assertIsEnabled()
        update(
            initial.copy(
                snapshot = stopped.copy(
                    state = DesktopWarpConnection.State.FAILED,
                    sessionPresent = true,
                    errorMessage = "Cleanup required",
                ),
            ),
        )
        onNodeWithText("Cleanup required").assertExists()
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        onNodeWithText("Сгенерировать").assertIsNotEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsNotEnabled()
        update(initial.copy(snapshot = stopped.copy(state = DesktopWarpConnection.State.FAILED)))
        warpProfileAction(profile.name, edit = true).assertIsEnabled()
        onNodeWithText("Сгенерировать").assertIsEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsEnabled()
        assertTrue(calls.events.isEmpty())
    }

    @Test
    fun `shared policy disables profile operations without showing a policy notice`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("home", "Home", ipv6 = false)
        render(State(listOf(profile), profile.id, stopped, sharedPolicy = true), calls)

        onNodeWithText(ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE).assertDoesNotExist()
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        onNodeWithText("Сгенерировать").assertIsNotEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsNotEnabled()
        onNodeWithText("Подключить").assertDoesNotExist()
    }

    @Test
    fun `profile storage description matches the runtime platform`() {
        val linux = desktopWarpProfileStorageDescription(DesktopWarpPlatform.LINUX_X64)
        val windows = desktopWarpProfileStorageDescription(DesktopWarpPlatform.WINDOWS_X64)
        val unsupported = desktopWarpProfileStorageDescription(DesktopWarpPlatform.UNSUPPORTED)

        assertTrue("На Linux" in linux)
        assertTrue("системному помощнику" in linux)
        assertTrue("DPAPI" !in linux)
        assertTrue("На Windows" in windows)
        assertTrue("системным шифрованием DPAPI на уровне компьютера" in windows)
        assertTrue("удаляется после отключения" in windows)
        assertTrue("DPAPI" !in unsupported)
        assertTrue("Способ обработки конфигурации зависит от платформы" in unsupported)
    }

    @Test
    fun `WARP information links open only after an explicit user click`() = runComposeUiTest {
        val calls = Calls()
        render(State(emptyList(), null, stopped), calls)
        mainClock.autoAdvance = false

        assertTrue(calls.openedInfoLinks.isEmpty())
        onNodeWithTag("warp_info_button").performClick()
        onNodeWithText(
            "Если автогенерация не работает — попробуйте получить конфиг с одного из сайтов и импортируйте .conf файл.",
        ).assertIsDisplayed()
        onNodeWithText("Скачайте файл .conf", substring = true).assertDoesNotExist()
        onNodeWithTag("warp_info_link_https://ptechgithub.github.io/wg/").performClick()
        onNodeWithTag("warp_info_link_https://warp-mirrors.vercel.app/").performClick()

        assertEquals(
            listOf(
                URI("https://ptechgithub.github.io/wg/"),
                URI("https://warp-mirrors.vercel.app/"),
            ),
            calls.openedInfoLinks,
        )
    }

    @Test
    fun `WARP information links remain available when system browser is unavailable`() = runComposeUiTest {
        val calls = Calls()
        render(State(emptyList(), null, stopped), calls, canOpenInfoLinks = false)

        onNodeWithTag("warp_info_button").performClick()
        onNodeWithTag("warp_info_link_https://ptechgithub.github.io/wg/").assertIsEnabled()
        onNodeWithTag("warp_info_link_https://warp-mirrors.vercel.app/").assertIsEnabled()
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertDoesNotExist()
        assertTrue(calls.openedInfoLinks.isEmpty())
    }

    @Test
    fun `profile list supports selection, edit, immediate delete, and import`() = runComposeUiTest {
        val calls = Calls()
        val first = slot("first", "Home WARP", ipv6 = false)
        val second = slot("second", "Travel WARP", ipv6 = true)
        render(State(listOf(first, second), "second", stopped, importError = "Файл не распознан"), calls)

        onNodeWithText("Файл не распознан").assertIsDisplayed()
        onNodeWithText("Home WARP").assertIsDisplayed()
        onNodeWithText("Travel WARP").assertIsDisplayed()

        click("Home WARP")
        assertTrue("select:first" in calls.events)

        warpProfileAction("Travel WARP", edit = true).performClick()
        onNodeWithText("Редактировать конфиг").assertIsDisplayed()
        onNodeWithText("Home WARP").assertDoesNotExist()
        onNode(hasSetTextAction() and hasText("Travel WARP")).performTextReplacement("Roaming")
        onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("1360")
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        onNodeWithText("Проверьте значения и сохранение профиля.").assertIsDisplayed()
        calls.acceptEdit = true
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        assertEquals(2, calls.edits.size)
        assertEquals("1360", calls.edits.last().mtu)
        assertEquals("Roaming", calls.edits.last().name)
        assertEquals("second", calls.edits.last().slotId)

        warpProfileAction("Home WARP", edit = true).performClick()
        onNodeWithTag("warp_edit_name").performTextReplacement("Discarded")
        onNodeWithTag("warp_edit_back").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithText("Home WARP").assertIsDisplayed()
        onNodeWithText("Discarded").assertDoesNotExist()
        onNodeWithTag("warp_edit_name").assertDoesNotExist()
        assertEquals(2, calls.edits.size)

        warpProfileAction("Home WARP", edit = false).performClick()
        onNodeWithText("Удалить профиль?").assertDoesNotExist()
        waitForIdle()
        assertTrue("delete:first" in calls.events)

        onNodeWithText("Создать копию").assertDoesNotExist()
        onNodeWithText("Сгенерировать").assertIsEnabled()
        onNodeWithTag("warp_import_button").performClick()
        assertTrue("import" in calls.events)
    }

    @Test
    fun `registration blocks an open profile draft until registration ends`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("home", "Home", ipv6 = true)
        val initial = State(listOf(profile), profile.id, stopped)
        val update = render(initial, calls)
        warpProfileAction(profile.name, edit = true).performClick()
        onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("1360")
        update(initial.copy(registering = true, current = 1, total = 2))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        assertTrue(calls.edits.isEmpty())
        update(initial)
        onNode(hasSetTextAction() and hasText("1360")).assertExists()
        onNodeWithText("Сохранить").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(profile.id, calls.edits.single().slotId)
        assertEquals("1360", calls.edits.single().mtu)
    }

    @Test
    fun `pending cleanup locks an open WARP draft until disconnect succeeds`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("home", "Home", ipv6 = true)
        val initial = State(listOf(profile), profile.id, stopped)
        val update = render(initial, calls)
        warpProfileAction(profile.name, edit = true).performClick()
        onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("1360")
        val retained = stopped.copy(state = DesktopWarpConnection.State.FAILED, sessionPresent = true)
        update(initial.copy(snapshot = retained))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        update(initial.copy(snapshot = stopped.copy(operationPending = true)))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        update(initial.copy(profiles = listOf(slot("home", "Replacement", ipv6 = false))))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        assertTrue(calls.edits.isEmpty())
        update(initial)
        onNode(hasSetTextAction() and hasText("1360")).assertExists()
        onNodeWithText("Сохранить").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(profile.id, calls.edits.single().slotId)
        assertEquals("1360", calls.edits.single().mtu)
        onNodeWithText("Редактировать конфиг").assertDoesNotExist()
    }

    @Test
    fun `open WARP confirmations cannot change a busy or replaced profile`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("home", "Home", ipv6 = true)
        val initial = State(listOf(profile), profile.id, stopped)
        val update = render(initial, calls)
        val busy = initial.copy(snapshot = stopped.copy(operationPending = true))
        val replaced = initial.copy(profiles = listOf(slot("home", "Replacement", ipv6 = false)))

        warpProfileAction(profile.name, edit = true).performClick()
        onNode(hasSetTextAction() and hasText("Home")).performTextReplacement("New name")
        update(busy)
        onNodeWithText("Сохранить").assertIsNotEnabled()
        update(replaced)
        onNodeWithText("Сохранить").assertIsNotEnabled()
        onNodeWithText("Профиль изменился или удалён. Закройте окно и откройте профиль заново.").assertExists()
        update(initial.copy(profiles = emptyList(), selected = null))
        onNodeWithText("Сохранить").assertIsNotEnabled()
        update(initial)
        onNodeWithText("Сохранить").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals("New name", calls.edits.single().name)

        update(busy)
        warpProfileAction(profile.name, edit = false).assertIsNotEnabled()
        update(initial)
        warpProfileAction(profile.name, edit = false).performClick()
        waitForIdle()
        assertEquals(listOf("delete:home"), calls.events)
    }

    @Test
    fun `profile editor exposes DNS presets through the existing edit action`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("dns", "DNS WARP", ipv6 = false)
        render(State(listOf(profile), "dns", stopped), calls)

        warpProfileAction(profile.name, edit = true).performClick()
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        assertTrue(onNodeWithTag("warp_edit_priv").fetchSemanticsNode().config.contains(SemanticsProperties.Password))
        onNodeWithTag("warp_edit_mtu").assertExists()
        onNodeWithTag("warp_dns_presets").assertExists()
        onNodeWithTag("warp_edit_dns").assertExists()
        val googleDns = DnsPresets.ALL.first { it.id == "google" }.servers.joinToString(", ")
        onNodeWithTag("warp_dns_preset_google").performScrollTo().performClick().assertIsSelected()
        onNodeWithTag("warp_edit_dns").performScrollTo().assertIsDisplayed().assertTextContains(googleDns)
        onNodeWithText("отдельный DNS для адреса узла", substring = true).assertDoesNotExist()
        onNodeWithTag("warp_doh_section").assertDoesNotExist()
        onNodeWithTag("warp_tweaks_ep_engage_4500").performScrollTo().performClick()
        onNodeWithTag("warp_tweaks_awg_off").performScrollTo().performClick()
        onNodeWithTag("warp_edit_pub").performScrollTo().performTextReplacement("fixture-public")
        onNodeWithTag("warp_edit_h4").performScrollTo().performTextReplacement("123")
        onNodeWithText("Сохранить").performClick()
        waitForIdle()

        assertEquals(googleDns, calls.edits.single().dns)
        assertEquals("engage.cloudflareclient.com:4500", calls.edits.single().endpoint)
        assertEquals("0", calls.edits.single().jc)
        assertEquals("fixture-public", calls.edits.single().publicKey)
        assertEquals("123", calls.edits.single().h4)
    }

    @Test
    fun `runtime, registration, cooldown, and empty states are rendered`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = true)
        val update = render(State(emptyList(), null, stopped), calls)

        onNodeWithText("Конфиг не сгенерирован").assertIsDisplayed()
        val generate = onNodeWithTag("warp_generate_button").fetchSemanticsNode().boundsInRoot
        val importFile = onNodeWithTag("warp_import_button_empty").fetchSemanticsNode().boundsInRoot
        assertTrue(importFile.top >= generate.bottom)
        assertEquals(generate.width, importFile.width, 0.1f)
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithText(DESKTOP_WARP_RUNTIME_TITLE).assertDoesNotExist()

        update(
            State(
                listOf(profile),
                "only",
                stopped.copy(state = DesktopWarpConnection.State.STARTING, operationPending = true),
                registering = true,
                progress = "Регистрация устройства",
                current = 2,
                total = 5,
            ),
        )
        onNodeWithText("Подключение…").assertDoesNotExist()
        onNodeWithText("Регистрация устройства", substring = true).assertExists()
        onNodeWithText("Создать копию").assertDoesNotExist()
        onAllNodesWithTag("warp_import_button").assertCountEquals(0)
        onAllNodesWithTag("warp_generate_button").assertCountEquals(0)
        onNodeWithTag("warp_cancel_button").assertIsEnabled()
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        warpProfileAction(profile.name, edit = false).assertIsNotEnabled()
        onNodeWithTag("warp_cancel_button").performClick()
        assertTrue("cancel" in calls.events)

        update(
            State(
                listOf(profile),
                "only",
                stopped.copy(state = DesktopWarpConnection.State.STOPPING, operationPending = true),
                cooldownMs = 95_000L,
            ),
        )
        onNodeWithText("Отключение…").assertDoesNotExist()
        onNodeWithText("Следующая генерация через", substring = true).assertExists()
        onNodeWithText("Сгенерировать").assertIsNotEnabled()

        update(
            State(
                listOf(profile),
                "missing",
                stopped.copy(
                    state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                    activeProfileName = "Only WARP",
                    peerHandshakeConfirmed = true,
                    errorMessage = "Туннель потерял handshake",
                ),
            ),
        )
        onNodeWithText("Туннель потерял handshake").assertIsDisplayed()
        warpProfileAction(profile.name, edit = true).assertIsNotEnabled()
        onNodeWithText("Отключить").assertDoesNotExist()
        onNodeWithText(DESKTOP_WARP_RUNTIME_TITLE).assertDoesNotExist()
        update(State(listOf(profile), "only", stopped))
        warpProfileAction(profile.name, edit = true).assertIsEnabled()
    }

    @Test
    fun `missing Windows service blocks connection but keeps profile import available`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = true)
        render(State(listOf(profile), "only", stopped), calls)
        onNodeWithText("Импорт профиля").assertDoesNotExist()
        onNodeWithText("• The privileged Windows VPN service is not installed or unavailable").assertDoesNotExist()
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithTag("warp_import_button").performClick()
        assertEquals(listOf("import"), calls.events)
    }

    @Test
    fun `information link opener failures leave the dialog usable`() = runComposeUiTest {
        val calls = Calls()
        var openAttempts = 0
        render(
            State(emptyList(), null, stopped),
            calls,
            openInfoLink = {
                openAttempts++
                error("browser launch failed: $it")
            },
        )

        onNodeWithTag("warp_info_button").performClick()
        onNodeWithText(
            "Если автогенерация не работает — попробуйте получить конфиг с одного из сайтов и импортируйте .conf файл.",
        ).assertIsDisplayed()
        onNodeWithText("Скачайте файл .conf", substring = true).assertDoesNotExist()
        onNodeWithTag("warp_info_link_https://ptechgithub.github.io/wg/").performClick()
        assertEquals(1, openAttempts)
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertDoesNotExist()
        onNodeWithTag("warp_info_link_https://ptechgithub.github.io/wg/").assertIsEnabled()
        onNodeWithTag("warp_info_link_https://warp-mirrors.vercel.app/").assertIsEnabled().performClick()
        assertEquals(2, openAttempts)
        onNodeWithText(
            "Если автогенерация не работает — попробуйте получить конфиг с одного из сайтов и импортируйте .conf файл.",
        ).assertIsDisplayed()
    }

    @Test
    fun `import success animation replays for success but not failure`() = runComposeUiTest {
        val initial = State(emptyList(), null, stopped)
        val calls = Calls()
        val update = render(initial, calls)
        mainClock.autoAdvance = false
        fun advanceAnimation(milliseconds: Long) {
            val end = mainClock.currentTime + milliseconds
            while (mainClock.currentTime < end) {
                mainClock.advanceTimeByFrame()
                waitForIdle()
            }
        }

        onNodeWithTag("warp_import_success").assertDoesNotExist()
        onNodeWithTag("warp_import_button_empty").assertIsDisplayed().performClick()
        assertEquals(listOf("import"), calls.events)
        val profile = slot("home", "Home WARP", ipv6 = false)
        val imported = State(listOf(profile), profile.id, stopped, importSuccessCount = 1)
        update(imported)
        advanceAnimation(650)
        onNodeWithText(profile.name).assertIsDisplayed()
        onNodeWithTag("warp_import_success").assertIsDisplayed()
        advanceAnimation(1_600)
        onNodeWithTag("warp_import_success").assertDoesNotExist()

        onNodeWithTag("warp_import_button").assertIsDisplayed().performClick()
        assertEquals(listOf("import", "import"), calls.events)
        update(imported.copy(importError = "Import failed"))
        advanceAnimation(650)
        onNodeWithText("Import failed").assertIsDisplayed()
        onNodeWithText(profile.name).assertIsDisplayed()
        onNodeWithTag("warp_import_success").assertDoesNotExist()

        onNodeWithTag("warp_import_button").assertIsDisplayed().performClick()
        assertEquals(listOf("import", "import", "import"), calls.events)
        update(imported.copy(importSuccessCount = 2))
        advanceAnimation(650)
        onNodeWithText("Import failed").assertDoesNotExist()
        onNodeWithTag("warp_import_success").assertIsDisplayed()
        advanceAnimation(1_600)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
    }
}
