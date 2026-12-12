package ru.ozero.desktop.settings

import ru.ozero.desktop.windowsWarpSupport
import java.net.URI
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.WarpEditDraft

@OptIn(ExperimentalTestApi::class)
class WarpProfileSettingsScreenTest {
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

    private val stopped = DesktopWarpConnection.Snapshot(
        state = DesktopWarpConnection.State.STOPPED,
        operationPending = false,
        errorMessage = null,
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
    )

    private class Calls {
        val events = mutableListOf<String>()
        val edits = mutableListOf<WarpEditDraft>()
        val openedInfoLinks = mutableListOf<URI>()
        var acceptEdit = false
    }

    private data class State(
        val profiles: List<DesktopWarpProfileSlot>,
        val selected: String?,
        val snapshot: DesktopWarpConnection.Snapshot,
        val importError: String? = null,
        val registering: Boolean = false,
        val progress: String? = null,
        val current: Int = 0,
        val total: Int = 0,
        val cooldownMs: Long = 0L,
        val sessionStatus: String? = null,
        val runtime: DesktopWarpRuntimeSupport? = null,
    )

    private fun ComposeUiTest.render(
        initial: State,
        calls: Calls,
        canOpenInfoLinks: Boolean = true,
        serviceAvailable: Boolean = true,
        openInfoLink: ((URI) -> Unit)? = null,
    ): (State) -> Unit {
        var state by mutableStateOf(initial)
        setContent {
            Box(Modifier.size(900.dp, 1400.dp)) {
                CompositionLocalProvider(
                    LocalDesktopSessionStatus provides state.sessionStatus,
                    LocalWarpInfoLinkEnvironment provides WarpInfoLinkEnvironment(
                        canOpenLinks = canOpenInfoLinks,
                        openLink = openInfoLink ?: { uri ->
                            calls.openedInfoLinks.add(uri)
                            Unit
                        },
                    ),
                ) {
                    OzeroDesktopTheme {
                        WarpProfileSettingsScreen(
                            runtimeSupport = state.runtime ?: windowsWarpSupport(serviceAvailable),
                            profiles = state.profiles,
                            selectedProfileId = state.selected,
                            importError = state.importError,
                            connectionSnapshot = state.snapshot,
                            registrationInProgress = state.registering,
                            registrationProgress = state.progress,
                            registrationCurrent = state.current,
                            registrationTotal = state.total,
                            cooldownRemainingMs = state.cooldownMs,
                            actions = WarpProfileActions(
                                onGenerate = { calls.events += "generate" },
                                onCancelGenerate = { calls.events += "cancel" },
                                onImport = { calls.events += "import" },
                                onConnect = { calls.events += "connect" },
                                onDisconnect = { calls.events += "disconnect" },
                                onCreateCopy = { calls.events += "copy" },
                                onSelect = { calls.events += "select:$it" },
                                onRename = { id, name -> calls.events += "rename:$id:$name" },
                                onEdit = { draft ->
                                    calls.edits += draft
                                    calls.acceptEdit
                                },
                                onDelete = { calls.events += "delete:$it" },
                            ),
                        )
                    }
                }
            }
        }
        return { next ->
            state = next
            waitForIdle()
        }
    }

    @Test
    fun `WARP information links open only after an explicit user click`() = runComposeUiTest {
        val calls = Calls()
        render(State(emptyList(), null, stopped), calls)
        mainClock.autoAdvance = false

        assertTrue(calls.openedInfoLinks.isEmpty())
        click("Информация о WARP")
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
        onNodeWithTag("warp_info_wireguard").performClick()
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

        click("Информация о WARP")
        onNodeWithTag("warp_info_wireguard").assertIsNotEnabled()
        onNodeWithTag("warp_info_mirrors").assertIsNotEnabled()
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertIsDisplayed()
        assertTrue(calls.openedInfoLinks.isEmpty())
    }

    private fun ComposeUiTest.click(
        text: String,
        index: Int = 0,
        substring: Boolean = false,
    ): SemanticsNodeInteraction =
        onAllNodesWithText(text, substring = substring)[index].also {
            it.performScrollTo()
            it.performClick()
            waitForIdle()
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

        click("Переименовать", index = 1)
        onNodeWithText("Переименовать профиль").assertIsDisplayed()
        onNode(hasSetTextAction() and hasText("Travel WARP")).performTextReplacement("Roaming")
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        assertTrue("rename:second:Roaming" in calls.events)

        click("Переименовать", index = 0)
        onNodeWithText("Отмена").performClick()
        waitForIdle()

        click("Изменить", index = 1)
        onNodeWithText("Редактировать конфиг").assertIsDisplayed()
        onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("1360")
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        onNodeWithText("Проверьте значения и сохранение профиля.").assertIsDisplayed()
        calls.acceptEdit = true
        onNodeWithText("Сохранить").performClick()
        waitForIdle()
        assertEquals(2, calls.edits.size)
        assertEquals("1360", calls.edits.last().mtu)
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
    fun `profile editor exposes DNS presets through the existing edit action`() = runComposeUiTest {
        val calls = Calls().apply { acceptEdit = true }
        val profile = slot("dns", "DNS WARP", ipv6 = false)
        render(State(listOf(profile), "dns", stopped), calls)

        click("Изменить")
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        onNodeWithTag("warp_edit_mtu").assertExists()
        onNodeWithTag("warp_dns_presets").assertExists()
        onNodeWithTag("warp_edit_dns").assertExists()
        onNodeWithTag("warp_dns_preset_google").performScrollTo().performClick()
        onNodeWithText("Сохранить").performClick()
        waitForIdle()

        assertEquals(DnsPresets.ALL.first { it.id == "google" }.servers.joinToString(", "), calls.edits.single().dns)
    }

    @Test
    fun `runtime, registration, cooldown, and empty states are rendered`() = runComposeUiTest {
        val calls = Calls()
        val profile = slot("only", "Only WARP", ipv6 = true)
        val update = render(State(emptyList(), null, stopped), calls)

        onNodeWithText("Конфиг ещё не добавлен").assertIsDisplayed()
        val generate = onNodeWithTag("warp_generate_button").fetchSemanticsNode().boundsInRoot
        val importFile = onNodeWithTag("warp_import_button_empty").fetchSemanticsNode().boundsInRoot
        assertTrue(importFile.top >= generate.bottom)
        assertEquals(generate.width, importFile.width, 0.1f)
        onNodeWithText("Подключить").assertIsNotEnabled()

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
        onNodeWithText("Переименовать").assertIsNotEnabled()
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
        onNodeWithText("Переименовать").assertIsNotEnabled()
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
                            onRename = { _, _ -> },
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

        onNodeWithText("Состояние: требуется очистка").assertIsDisplayed()
        onNodeWithText("Не удалось остановить интерфейс").assertIsDisplayed()
        onNodeWithText("Подключить").assertIsNotEnabled()
        onNodeWithText("Отключить").assertIsEnabled().performClick()
        onNodeWithText("Переименовать").assertIsNotEnabled()
        onNodeWithText("Создать копию").assertIsNotEnabled()
        assertEquals(listOf("disconnect"), calls.events)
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
        onNodeWithText("Переименовать").assertIsNotEnabled()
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

        click("Информация о WARP")
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
        onNodeWithTag("warp_info_wireguard").performClick()
        assertEquals(1, openAttempts)
        onNodeWithText("Внешние информационные ресурсы WARP.").assertIsDisplayed()
    }

    private fun slot(
        id: String,
        name: String,
        ipv6: Boolean,
        endpoint: String = "198.51.100.1:2408",
        ipv6Address: String = "2606:4700:110:8a36::2",
    ): DesktopWarpProfileSlot = DesktopWarpProfileSlot(
        id = id,
        name = name,
        profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32${if (ipv6) ", $ipv6Address/128" else ""}
                DNS = 1.1.1.1
                MTU = 1280
                Jc = 5
                Jmin = 100
                Jmax = 200

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = $endpoint
                PersistentKeepalive = 25
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        },
    )

    @Test
    fun `draft survives a pending operation and preserves individual peer and interface fields`() = runComposeUiTest {
        val calls = Calls()
        val initial = State(listOf(slot("a", "Travel", ipv6 = false)), "a", stopped)
        val update = render(initial, calls)
        click("Переименовать")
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
        onNodeWithText("Подключить").assertIsNotEnabled()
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
        onNodeWithText("Подключить").assertIsNotEnabled()
        click("Импорт из файла .conf")
        val ready = runtime.copy(state = DesktopWarpRuntimeState.CONNECT_READY)
        update(initial.copy(runtime = ready))
        onNodeWithText("Что потребуется для подключения:").assertDoesNotExist()
        onNodeWithText("Подключить").assertIsEnabled()
        click("Подключить")
        assertEquals(listOf("import", "connect"), calls.events)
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
