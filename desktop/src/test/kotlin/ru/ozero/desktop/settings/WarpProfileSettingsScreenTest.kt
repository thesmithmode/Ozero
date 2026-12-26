package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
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
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopHomeAccess
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpGeneratorPreset
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.windowsWarpSupport
import ru.ozero.enginewarp.DnsPresets

@OptIn(ExperimentalTestApi::class)
internal class WarpProfileSettingsScreenTest : WarpProfileSettingsScreenTestFixture() {
    @Test
    fun `public WARP generator requires consent and offers distinct supported profiles`() = runComposeUiTest {
        val generated = mutableListOf<DesktopWarpGeneratorPreset>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 800.dp)) {
                    WarpProfileSettingsScreen(
                        runtimeSupport = windowsWarpSupport(serviceAvailable = true),
                        profiles = emptyList(),
                        selectedProfileId = null,
                        importError = null,
                        connectionSnapshot = stopped,
                        registrationInProgress = false,
                        registrationProgress = null,
                        registrationCurrent = 0,
                        registrationTotal = 0,
                        cooldownRemainingMs = 0L,
                        actions = WarpProfileActions(
                            onGenerate = {},
                            onGenerateFromCyberportal = generated::add,
                            onCancelGenerate = {},
                            onImport = {},
                            onConnect = {},
                            onDisconnect = {},
                            onCreateCopy = {},
                            onSelect = {},
                            onEdit = { false },
                            onDelete = {},
                        ),
                    )
                }
            }
        }

        onNodeWithText("They see your IP and generate your WARP private key", substring = true).assertIsDisplayed()
        onNodeWithTag("warp_generate_cyberportal_button").performScrollTo().performClick()
        onNodeWithTag("warp_cyberportal_consent_dialog").assertIsDisplayed()
        onNodeWithText("The third-party server", substring = true).assertIsDisplayed()
        onNodeWithText("Create standard profile").assertIsDisplayed()
        onNodeWithText("Create AmneziaWG profile").assertIsDisplayed()
        val dialog = onNodeWithTag("warp_cyberportal_consent_dialog").captureToImage()
        val pixels = IntArray(dialog.width * dialog.height)
        dialog.readPixels(pixels)
        val screenshot = BufferedImage(dialog.width, dialog.height, BufferedImage.TYPE_INT_ARGB)
        screenshot.setRGB(0, 0, dialog.width, dialog.height, pixels, 0, dialog.width)
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        assertTrue(ImageIO.write(screenshot, "png", directory.resolve("warp-cyberportal-consent-360.png")))
        assertTrue(generated.isEmpty())
        onNodeWithText("Create AmneziaWG profile").performClick()
        assertEquals(listOf(DesktopWarpGeneratorPreset.AMNEZIA_ADVANCED), generated)
    }

    @Test
    fun `public WARP consent is localized and cancellation does not generate`() = runComposeUiTest {
        var generated = false
        var ordinaryRequests = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 800.dp)) {
                    WarpProfileSettingsScreen(
                        runtimeSupport = windowsWarpSupport(serviceAvailable = true),
                        profiles = emptyList(),
                        selectedProfileId = null,
                        importError = null,
                        connectionSnapshot = stopped,
                        registrationInProgress = false,
                        registrationProgress = null,
                        registrationCurrent = 0,
                        registrationTotal = 0,
                        cooldownRemainingMs = 0L,
                        actions = WarpProfileActions(
                            onGenerate = { ordinaryRequests++ },
                            onGenerateFromCyberportal = { generated = true },
                            onCancelGenerate = {},
                            onImport = {},
                            onConnect = {},
                            onDisconnect = {},
                            onCreateCopy = {},
                            onSelect = {},
                            onEdit = { false },
                            onDelete = {},
                        ),
                    )
                }
            }
        }
        onNodeWithText("Они видят ваш IP и создают приватный ключ WARP", substring = true).assertIsDisplayed()
        onNodeWithTag("warp_generate_cyberportal_button").performScrollTo().performClick()
        onNodeWithText("Сторонний сервер", substring = true).assertIsDisplayed()
        onNodeWithText("Создать стандартный профиль").assertIsDisplayed()
        onNodeWithText("Создать профиль AmneziaWG").assertIsDisplayed()
        assertFalse(generated)
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("warp_cyberportal_consent_dialog").assertDoesNotExist()
        assertEquals(0, ordinaryRequests)
        assertFalse(generated)
        onNodeWithTag("warp_generate_button").performScrollTo().performClick()
        assertEquals(1, ordinaryRequests)
        assertFalse(generated)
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
        onNodeWithText("Runtime failed").assertExists()
        onNodeWithText("Import failed").assertExists()
        update(initial.copy(profiles = emptyList()))
        onNodeWithText("Runtime failed\nImport failed").assertExists()
        update(initial.copy(importError = "Runtime failed"))
        onAllNodesWithText("Runtime failed").assertCountEquals(1)
    }

    @Test
    fun `failed sessions must be cleaned up before editing or connecting again`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("home", "Home", ipv6 = false)
        val initial = State(listOf(profile), "missing", stopped)
        val update = render(initial, calls)

        onNodeWithText("Подключить").assertIsEnabled()
        onNodeWithText("Отключить").assertIsNotEnabled()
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
        onNodeWithText("Подключить").assertIsNotEnabled()
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Сгенерировать").assertIsNotEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsNotEnabled()
        onNodeWithText("Отключить").assertIsEnabled().performClick()
        update(initial.copy(snapshot = stopped.copy(state = DesktopWarpConnection.State.FAILED)))
        onNodeWithText("Подключить").assertIsEnabled()
        onNodeWithText("Изменить").assertIsEnabled()
        onNodeWithText("Сгенерировать").assertIsEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsEnabled()
        onNodeWithText("Отключить").assertIsNotEnabled()
        assertEquals(listOf("disconnect"), calls.events)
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
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
        onNodeWithText("Скачайте файл .conf", substring = true).assertExists()
        onNodeWithTag("warp_info_wireguard").performScrollTo().performClick()
        onNodeWithTag("warp_info_mirrors").performClick()

        assertEquals(
            listOf(
                URI("https://ptechgithub.github.io/wg/"),
                URI("https://warp-mirrors.vercel.app/"),
            ),
            calls.openedInfoLinks,
        )
    }

    @Test
    fun `WARP information links are disabled when system browser is unavailable`() = runComposeUiTest {
        val calls = Calls()
        render(State(emptyList(), null, stopped), calls, canOpenInfoLinks = false)

        onNodeWithTag("warp_info_button").performClick()
        onNodeWithTag("warp_info_wireguard").assertIsNotEnabled()
        onNodeWithTag("warp_info_mirrors").assertIsNotEnabled()
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertIsDisplayed()
        assertTrue(calls.openedInfoLinks.isEmpty())
    }

    @Test
    fun `profile list supports selection, rename, edit, delete, copy, generate, and import`() = runComposeUiTest {
        val calls = Calls()
        val first = slot("first", "Home WARP", ipv6 = false)
        val second = slot("second", "Travel WARP", ipv6 = true)
        render(State(listOf(first, second), "second", stopped, importError = "Файл не распознан"), calls)

        onNodeWithText("Файл не распознан").assertIsDisplayed()
        onNodeWithText("Профили").assertIsDisplayed()

        click("Home WARP")
        assertTrue("select:first" in calls.events)

        click("Изменить", index = 1)
        onNodeWithText("Редактировать конфиг").assertIsDisplayed()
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

        click("Изменить", index = 0)
        onNodeWithText("Отмена").performClick()
        waitForIdle()

        click("Удалить", index = 0)
        onNodeWithText("Удалить профиль?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        waitForIdle()
        click("Удалить", index = 1)
        onAllNodesWithText("Удалить").let { nodes ->
            nodes[nodes.fetchSemanticsNodes().size - 1].performClick()
        }
        waitForIdle()
        assertTrue("delete:second" in calls.events)

        click("Создать копию")
        click("Сгенерировать")
        click("Импорт из файла .conf")
        assertTrue(calls.events.containsAll(listOf("copy", "generate", "import")))
    }

    @Test
    fun `registration blocks an open profile draft until registration ends`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("home", "Home", ipv6 = true)
        val initial = State(listOf(profile), profile.id, stopped)
        val update = render(initial, calls)
        click("Изменить")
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
        click("Изменить")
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

        click("Изменить")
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

        click("Удалить")
        update(busy)
        onNodeWithText("Удалить профиль?").assertExists()
        onNodeWithTag("warp_delete_confirmation").assertIsNotEnabled()
        update(replaced)
        onNodeWithText("Удалить профиль?").assertExists()
        onNodeWithTag("warp_delete_confirmation").assertIsNotEnabled()
        onNodeWithText("Профиль изменился или удалён. Закройте окно и откройте профиль заново.").assertExists()
        update(initial.copy(profiles = emptyList(), selected = null))
        onNodeWithText("Удалить профиль?").assertExists()
        onNodeWithTag("warp_delete_confirmation").assertIsNotEnabled()
        update(initial)
        onNodeWithTag("warp_delete_confirmation").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf("delete:home"), calls.events)
    }

    @Test
    fun `profile editor exposes DNS presets through the existing edit action`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("dns", "DNS WARP", ipv6 = false)
        render(State(listOf(profile), "dns", stopped), calls)

        click("Изменить")
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        assertTrue(onNodeWithTag("warp_edit_priv").fetchSemanticsNode().config.contains(SemanticsProperties.Password))
        onNodeWithTag("warp_edit_mtu").assertExists()
        onNodeWithTag("warp_dns_presets").assertExists()
        onNodeWithTag("warp_edit_dns").assertExists()
        onNodeWithTag("warp_dns_preset_google").performScrollTo().performClick()
        onNodeWithText("отдельный DNS для адреса узла", substring = true).assertExists()
        onNodeWithTag("warp_tweaks_ep_engage_4500").performScrollTo().performClick()
        onNodeWithTag("warp_tweaks_awg_off").performScrollTo().performClick()
        onNodeWithTag("warp_edit_pub").performScrollTo().performTextReplacement("fixture-public")
        onNodeWithTag("warp_edit_h4").performScrollTo().performTextReplacement("123")
        onNodeWithText("Сохранить").performClick()
        waitForIdle()

        assertEquals(DnsPresets.ALL.first { it.id == "google" }.servers.joinToString(", "), calls.edits.single().dns)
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
        onNodeWithText("Подключение…").assertIsDisplayed()
        onNodeWithText("Регистрация устройства", substring = true).assertExists()
        onNodeWithText("Создать копию").assertIsNotEnabled()
        onAllNodesWithTag("warp_import_button").assertCountEquals(0)
        onAllNodesWithTag("warp_generate_button").assertCountEquals(0)
        onNodeWithTag("warp_cancel_button").assertIsEnabled()
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Удалить").assertIsNotEnabled()
        click("Отменить генерацию")
        assertTrue("cancel" in calls.events)

        update(
            State(
                listOf(profile),
                "only",
                stopped.copy(state = DesktopWarpConnection.State.STOPPING, operationPending = true),
                cooldownMs = 95_000L,
            ),
        )
        onNodeWithText("Отключение…").assertIsDisplayed()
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
        onNodeWithTag(WARP_SELECTED_ENDPOINT_TEST_TAG).assertTextEquals("198.51.100.1:2408")
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Отключить").assertIsEnabled()
        click("Отключить")
        assertTrue("disconnect" in calls.events)

        update(
            State(
                listOf(profile),
                "only",
                stopped.copy(state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED, peerHandshakeConfirmed = false),
            ),
        )
        update(State(listOf(profile), "only", stopped))
        val connect = onNodeWithText("Подключить")
        connect.assertIsEnabled()
        click("Подключить")
        assertTrue("connect" in calls.events)
    }

    @Test
    fun `missing Windows service blocks connection but keeps profile import available`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = true)
        render(State(listOf(profile), "only", stopped), calls, serviceAvailable = false)
        onNodeWithText("Импорт профиля").assertExists()
        onNodeWithText("• The privileged Windows VPN service is not installed or unavailable").assertExists()
        onNodeWithText("Подключить").assertIsNotEnabled()
        click("Импорт из файла .conf")
        assertEquals(listOf("import"), calls.events)
    }

    @Test
    fun `selected profile values wrap in a narrow window`() = runComposeUiTest {
        val endpoint = "${"vpn-endpoint-subdomain.".repeat(7)}cloudflareclient.com:2408"
        val ipv6Address = "2001:0db8:0000:0000:0000:0000:0000:1234"
        val profile = slot(
            "narrow",
            "Narrow WARP",
            ipv6 = true,
            endpoint = endpoint,
            ipv6Address = ipv6Address,
        )
        var densityScale = 1f

        setContent {
            Box(Modifier.size(360.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    densityScale = LocalDensity.current.density
                    WarpProfileSettingsScreen(
                        runtimeSupport = windowsWarpSupport(serviceAvailable = true),
                        profiles = listOf(profile),
                        selectedProfileId = profile.id,
                        importError = null,
                        connectionSnapshot = stopped,
                        registrationInProgress = false,
                        registrationProgress = null,
                        registrationCurrent = 0,
                        registrationTotal = 0,
                        cooldownRemainingMs = 0L,
                        actions = WarpProfileActions(
                            onGenerate = {},
                            onCancelGenerate = {},
                            onImport = {},
                            onConnect = {},
                            onDisconnect = {},
                            onCreateCopy = {},
                            onSelect = {},
                            onEdit = { false },
                            onDelete = {},
                        ),
                    )
                }
            }
        }

        onAllNodesWithTag(WARP_SELECTED_ENDPOINT_TEST_TAG).assertCountEquals(1)
        val endpointNode = onNodeWithTag(WARP_SELECTED_ENDPOINT_TEST_TAG)
        endpointNode.performScrollTo()
        endpointNode.assertIsDisplayed()
        endpointNode.assertTextEquals(endpoint)
        assertTrue(
            endpointNode.fetchSemanticsNode().boundsInRoot.height / densityScale > 60f,
            "Long profile values must wrap instead of being clipped to one line",
        )
        val ipv6Node = onNodeWithText("$ipv6Address/128")
        ipv6Node.performScrollTo()
        ipv6Node.assertIsDisplayed()
        assertTrue(
            ipv6Node.fetchSemanticsNode().boundsInRoot.height / densityScale > 40f,
            "Long IPv6 values must wrap instead of being clipped to one line",
        )
    }

    @Test
    fun `confirmed WARP handshake does not override unavailable internet verification`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("linux", "Linux", ipv6 = false)
        val state = State(
            profiles = listOf(profile),
            selected = profile.id,
            snapshot = stopped.copy(
                state = DesktopWarpConnection.State.VERIFIED,
                peerHandshakeConfirmed = true,
                sessionPresent = true,
            ),
            sessionStatus = "Доступ в интернет не подтверждён",
        )
        val update = render(state, calls)
        onNodeWithText("Состояние: Доступ в интернет не подтверждён, handshake подтверждён").assertIsDisplayed()
        onNodeWithText("Состояние: подключён", substring = true).assertDoesNotExist()
        onNodeWithText("Отключить").assertIsEnabled()
        update(state.copy(sessionStatus = "Интернет проверен при запуске"))
        onNodeWithText("Состояние: Интернет проверен при запуске, handshake подтверждён").assertIsDisplayed()
    }

    @Test
    fun `unconfirmed WARP settings distinguish an active check from its final state`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("active", "WARP", ipv6 = false)
        val state = State(
            profiles = listOf(profile),
            selected = profile.id,
            snapshot = stopped.copy(
                state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                operationPending = true,
                sessionPresent = true,
            ),
            sessionStatus = "Доступ в интернет не подтверждён",
            access = DesktopHomeAccess.Unconfirmed,
        )
        val update = render(state, calls)
        onNodeWithText("Состояние: проверка внешнего трафика…").assertIsDisplayed()
        update(state.copy(snapshot = state.snapshot.copy(operationPending = false)))
        onNodeWithText("Состояние: Доступ в интернет не подтверждён").assertIsDisplayed()
        onNodeWithText("Отключить").assertIsEnabled()
        update(
            state.copy(snapshot = state.snapshot.copy(operationPending = false), access = DesktopHomeAccess.Checking),
        )
        onNodeWithText("Состояние: проверка внешнего трафика…").assertIsDisplayed()
        update(state.copy(snapshot = stopped))
        onNodeWithText("Состояние: отключён").assertIsDisplayed()
    }

    @Test
    fun `verified handshake and pending shutdown render distinct connection policies`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("verified", "Verified", ipv6 = false)
        val update = render(
            State(
                listOf(profile),
                profile.id,
                stopped.copy(
                    state = DesktopWarpConnection.State.VERIFIED,
                    activeProfileName = profile.name,
                    peerHandshakeConfirmed = true,
                    sessionPresent = true,
                ),
            ),
            calls,
        )

        onNodeWithText("Состояние: подключён, handshake подтверждён").assertIsDisplayed()
        onNodeWithText("Профиль туннеля: ${profile.name}").assertIsDisplayed()
        onNodeWithText("Подключить").assertIsNotEnabled()
        onNodeWithText("Отключить").assertIsEnabled().performClick()
        assertEquals(listOf("disconnect"), calls.events)

        update(
            State(
                listOf(profile),
                profile.id,
                stopped.copy(
                    state = DesktopWarpConnection.State.VERIFIED,
                    activeProfileName = profile.name,
                    peerHandshakeConfirmed = false,
                    sessionPresent = true,
                ),
            ),
        )
        onNodeWithText("Состояние: подключён").assertIsDisplayed()

        update(
            State(
                listOf(profile),
                profile.id,
                stopped.copy(state = DesktopWarpConnection.State.STOPPING, operationPending = true),
            ),
        )
        onNodeWithText("Состояние: остановка").assertIsDisplayed()
        onNodeWithText("Отключение…").assertIsNotEnabled()
        onNodeWithText("Изменить").assertIsNotEnabled()
        onNodeWithText("Импорт из файла .conf").assertIsNotEnabled()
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
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
        onNodeWithText("Скачайте файл .conf", substring = true).assertExists()
        onNodeWithTag("warp_info_wireguard").performScrollTo().performClick()
        assertEquals(1, openAttempts)
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
    }
}
