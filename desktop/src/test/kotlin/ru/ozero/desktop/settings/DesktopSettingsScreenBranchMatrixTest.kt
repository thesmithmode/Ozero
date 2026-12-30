package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsScreenBranchMatrixTest {
    @Test
    fun `Opera and MASQUE settings cover server catalog and account action states`() = runComposeUiTest {
        val operaState = mutableStateOf(OperaDesktopServerListState())
        var masqueActive by mutableStateOf(false)
        var masqueBusy by mutableStateOf(false)
        var masqueRegistered by mutableStateOf(false)
        var masqueError by mutableStateOf<String?>(null)
        var showMasque by mutableStateOf(false)
        val events = mutableListOf<String>()
        setContent {
            Box(Modifier.size(900.dp, 2200.dp)) {
                OzeroDesktopTheme {
                    Column {
                        if (showMasque) {
                            DesktopMasqueSettingsScreen(
                                registered = masqueRegistered, transport = MasqueTransport.AUTO,
                                autoEnabled = true, canClear = true, active = masqueActive,
                                busy = masqueBusy, error = masqueError,
                                onRegister = { events += "register" }, onClear = { events += "clear" },
                                onTransport = { events += "transport:$it" },
                                onAutoEnabled = { events += "masque-auto:$it" },
                            )
                        } else {
                            DesktopOperaSettingsScreen(
                                region = "EU", selection = "FASTEST", serverAddress = null,
                                serverList = operaState.value, autoEnabled = true, saveError = null,
                                onAutoEnabledChange = { events += "auto:$it" },
                                onCheckServers = { events += "check:$it" },
                                onSave = { region, selection, address ->
                                    events += "save:$region:$selection:$address"
                                    true
                                },
                            )
                        }
                    }
                }
            }
        }
        verifyOperaServerCatalog(operaState, events)

        showMasque = true
        waitForIdle()
        onNodeWithText("Зарегистрировать WARP").performClick()
        onNodeWithText("Условия Cloudflare").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        onNodeWithText("Зарегистрировать WARP").performClick()
        onNodeWithText("Принять и зарегистрировать").performClick()
        assertTrue("register" in events)
        onNodeWithText("Удалить профиль").performClick()
        onNodeWithText("Для следующего подключения потребуется новая регистрация.").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        masqueBusy = true
        masqueError = "Account diagnostic"
        waitForIdle()
        onNodeWithText("Выполняется операция…").assertExists()
        onNodeWithText("Зарегистрировать WARP").assertIsNotEnabled()
        onNodeWithText("Account diagnostic").assertIsDisplayed()
        masqueBusy = false
        masqueRegistered = true
        masqueActive = true
        waitForIdle()
        onNodeWithText("Профиль зарегистрирован").assertIsDisplayed()
        onNodeWithText("Удалить профиль").assertIsNotEnabled()
        onNodeWithText("HTTP/3").assertIsNotEnabled()
    }

    private fun ComposeUiTest.verifyOperaServerCatalog(
        operaState: MutableState<OperaDesktopServerListState>,
        events: List<String>,
    ) {
        // A missing catalog for the saved region is requested automatically, as on Android.
        waitForIdle()
        assertTrue("check:EU" in events)
        operaState.value = OperaDesktopServerListState(region = "EU", loading = true)
        waitForIdle()
        onNodeWithText("Проверяем серверы…").assertIsDisplayed()
        operaState.value = OperaDesktopServerListState(region = "EU")
        waitForIdle()
        onNodeWithText("Серверы не найдены").assertIsDisplayed()
        operaState.value = OperaDesktopServerListState(region = "EU", failed = true)
        waitForIdle()
        onNodeWithText("Не удалось получить список серверов").assertIsDisplayed()
        onNodeWithText("Проверить серверы").performClick()
        assertEquals(2, events.count { it == "check:EU" })
        operaState.value = OperaDesktopServerListState(
            region = "EU", servers = listOf(OperaDesktopServer("US", "United States", "us.example", "192.0.2.1", 443)),
        )
        waitForIdle()
        onNodeWithText("United States (1)").assertIsDisplayed()
        onNodeWithText("us.example").performClick()
        assertTrue(events.any { it.startsWith("save:EU:FASTEST:us.example,192.0.2.1:443") })
    }

    @Test
    fun `sing-box screen covers subscription diagnostics busy modes and saved profile states`(
        @TempDir dir: Path,
    ) = runComposeUiTest {
        val mainProfileJson = profileJson(listOf("main-1.example", "main-2.example"))
        val mainProfile = SingboxDesktopProfile.parse(mainProfileJson)
        var groups by mutableStateOf(diagnosticSubscriptions(mainProfileJson))
        val store = DesktopSubscriptionStore(dir.resolve("subscriptions.json"))

        val events = mutableListOf<String>()
        var selectedProfileId by mutableStateOf<String?>(null)
        var savedProfileId by mutableStateOf<String?>(null)
        var busyGroupId by mutableStateOf<String?>(ALL_SUBSCRIPTIONS_REFRESH_ID)
        var advanced by mutableStateOf(false)
        var preferencesError by mutableStateOf<String?>(null)
        var subscriptionError by mutableStateOf<String?>(null)
        setContent {
            Box(Modifier.size(900.dp, 2000.dp)) {
                OzeroDesktopTheme {
                    SingboxProfileSettingsScreen(
                        advanced = advanced,
                        navigation = SingboxNavigationActions(
                            onOpenAdvanced = { advanced = true },
                            onAdvancedBack = { advanced = false },
                        ),
                        importInputs = SingboxImportInputs(
                            profile = mainProfile,
                            profileId = "main-profile",
                            savedProfileId = savedProfileId,
                            importError = "Import diagnostic",
                            preferencesError = preferencesError,
                        ),
                        connectionSnapshot = stoppedSingboxConnection(),
                        subscriptionState = SingboxSubscriptionState(
                            subscriptions = groups,
                            subscriptionStoreAvailable = true,
                            refreshingSubscriptionId = busyGroupId,
                            subscriptionError = subscriptionError,
                        ),
                        selection = SingboxSubscriptionSelection(
                            selectedSubscriptionProfileId = selectedProfileId,
                            chainProfileIds = listOf("chain-profile"),
                            onChainProfileToggle = { id, enabled -> events += "chain:$id:$enabled" },
                        ),
                        subscriptionActions = SingboxSubscriptionActions(
                            onRefreshSubscription = { events += "refresh:$it" },
                            onRefreshAllSubscriptions = { events += "refresh-all" },
                            onAllowInsecureTlsRetry = { events += "insecure:${it.id}" },
                            onDisableInsecureTls = { events += "secure:$it" },
                            onImportManualLinks = { name, links ->
                                groups = groups + importDesktopManualSingboxGroup(store, emptyList(), name, links)
                                true
                            },
                        ),
                        onImport = {
                            events += "import"
                            true
                        },
                        onSaveSelection = { events += "save" },
                    )
                }
            }
        }

        verifySingboxRefreshDiagnostics(groups)

        verifySingboxAutoRefresh { busyGroupId = AUTO_SUBSCRIPTIONS_REFRESH_ID }

        busyGroupId = null
        selectedProfileId = "main-profile"
        waitForIdle()
        verifySingboxSelectedChain()
        verifySingboxSavedProfile { savedProfileId = "main-profile" }

        verifySingboxTlsAndDiagnostics(events, { preferencesError = it }, { subscriptionError = it })

        verifySingboxShareLinkImport(store)
    }

    private fun stoppedSingboxConnection() = SingboxDesktopConnection.Snapshot(
        state = DesktopVpnController.State.STOPPED,
        operationPending = false,
        disconnecting = false,
        errorMessage = null,
    )

    private fun ComposeUiTest.verifySingboxAutoRefresh(startAutoRefresh: () -> Unit) {
        onNodeWithText("Обновить все").assertDoesNotExist()
        startAutoRefresh()
        waitForIdle()
        openSingboxAdvancedMenu()
        onNodeWithText("Состояние").performClick()
        singboxText("Выполняется автообновление подписок…").assertExists()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
    }

    private fun ComposeUiTest.verifySingboxSelectedChain() {
        toggleSingboxGroup("chain-source")
        singboxText("Main profile").assertIsSelected().assertIsEnabled()
        singboxText("Звено 1").assertExists()
    }

    private fun ComposeUiTest.verifySingboxSavedProfile(save: () -> Unit) {
        openSingboxAdvancedMenu()
        onNodeWithText("Локальный профиль").performClick()
        onNodeWithText("Выбор сохранён").assertDoesNotExist()
        singboxText("Сохранить выбранный профиль").assertIsEnabled()
        singboxNode(androidx.compose.ui.test.hasTestTag("desktop-singbox-profile-actions")).performClick()
        onNodeWithText("Экспортировать JSON-профиль").performClick()
        onNodeWithText("Экспортировать профиль sing-box?").assertIsDisplayed()
        onAllNodesWithText("Отмена").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        save()
        waitForIdle()
        singboxText("Выбор сохранён").assertExists()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
    }

    private fun ComposeUiTest.verifySingboxRefreshDiagnostics(groups: List<DesktopSubscriptionGroup>) {
        openSingboxAdvancedMenu()
        onNodeWithText("Состояние").performClick()
        singboxText("Обновляются все подписки…").assertExists()
        singboxText("Для цепочки сначала выберите основной профиль из подписки.").assertExists()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        verifySubscriptionDiagnostics(groups)
        verifySubscriptionErrorMessages(groups.filter { it.lastRefreshErrorCode != null })
    }

    private fun ComposeUiTest.verifySingboxTlsAndDiagnostics(
        events: List<String>,
        setPreferencesError: (String?) -> Unit,
        setSubscriptionError: (String?) -> Unit,
    ) {
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
            .performScrollToKey("subscription:source-tls_certificate")
        onNodeWithTag("singbox-group-menu-source-tls_certificate").performClick()
        onNodeWithText("Сведения").performClick()
        onNodeWithText("Повторить без проверки сертификата").performClick()
        onNodeWithText("Отключить проверку TLS?").assertIsDisplayed()
        onNodeWithText("Доверять и повторить").performClick()
        waitForIdle()
        assertTrue("insecure:source-tls_certificate" in events, events.toString())
        onNodeWithText("Отмена").performClick()
        openSingboxAdvancedMenu()
        onNodeWithText("Локальный профиль").performClick()
        runOnIdle { setPreferencesError("Preferences diagnostic") }
        singboxText("Import diagnostic").assertExists()
        singboxText("Preferences diagnostic").assertExists()
        runOnIdle {
            setPreferencesError(null)
            setSubscriptionError("Global subscription diagnostic")
        }
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        openSingboxAdvancedMenu()
        onNodeWithText("Состояние").performClick()
        singboxText("Global subscription diagnostic").assertExists()
        runOnIdle { setSubscriptionError(null) }
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
    }

    private fun ComposeUiTest.openSingboxAdvancedMenu() {
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
    }

    private fun ComposeUiTest.verifySubscriptionErrorMessages(groups: List<DesktopSubscriptionGroup>) {
        listOf(
            "сертификат TLS не прошёл проверку",
            "сервер не ответил вовремя",
            "адрес сервера не найден",
            "сервер вернул ошибку HTTP",
            "не найдено поддерживаемых серверов",
            "ответ подписки слишком большой",
            "некорректный URL подписки",
            "неизвестная ошибка",
        ).forEachIndexed { index, message ->
            toggleSingboxGroup(groups[index].id)
            singboxText("Ошибка обновления: $message").assertExists()
        }
        onNodeWithText(
            "Пропущено серверов, не поддерживаемых desktop-версией sing-box:",
            substring = true,
        ).assertDoesNotExist()
    }

    private fun ComposeUiTest.verifySubscriptionDiagnostics(groups: List<DesktopSubscriptionGroup>) {
        groups.forEach { group ->
            onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:${group.id}")
            onNodeWithTag("singbox-group-menu-${group.id}").performClick()
            onNodeWithText("Сведения").performClick()
            val expiry = onNodeWithText("Подписка до:", substring = true)
            if (group.expiryDate > 0) expiry.assertExists() else expiry.assertDoesNotExist()
            onNodeWithText(
                if (group.lastRefreshErrorCode == null) " · успешно" else " · ошибка",
                substring = true,
            ).assertExists()
            onNodeWithText("Отмена").performClick()
        }
    }

    private fun ComposeUiTest.verifySingboxShareLinkImport(store: DesktopSubscriptionStore) {
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Добавить ссылки вручную").performClick()
        onNodeWithTag("singbox_manual_input")
            .performTextReplacement(
                "vless://00000000-0000-4000-8000-000000000000@edge.example:443?" +
                    "encryption=none&security=tls&sni=edge.example#Imported\n" +
                    "vless://00000000-0000-4000-8000-000000000000@other.example:443?" +
                    "encryption=none&security=tls&sni=other.example&type=splithttp&mode=unsupported#Unsupported",
            )
        onNodeWithTag("singbox_manual_save").performClick()
        waitForIdle()
        val imported = store.load().single { group -> group.profiles.any { it.name == "Imported" } }
        assertTrue(imported.local)
        assertEquals(1, imported.serverCount)
        assertEquals(1, imported.profiles.size)
        assertTrue("edge.example" in imported.profiles.single().profileJson)
        assertTrue(
            store.load().flatMap { it.profiles }.none {
                it.name == "Unsupported" || "other.example" in it.profileJson
            },
        )
    }

    @Test
    fun `WARP verified state keeps diagnostics without duplicate connection controls`() = runComposeUiTest {
        var snapshot by mutableStateOf(
            DesktopWarpConnection.Snapshot(
                state = DesktopWarpConnection.State.VERIFIED,
                operationPending = false,
                errorMessage = null,
                activeProfileName = "Verified profile",
                peerHandshakeConfirmed = true,
                receivedBytes = 0,
                sentBytes = 0,
                sessionPresent = true,
            ),
        )
        var importError by mutableStateOf<String?>("Import fallback")
        setContent {
            Box(Modifier.size(900.dp, 900.dp)) {
                OzeroDesktopTheme {
                    WarpProfileSettingsScreen(
                        profiles = emptyList(),
                        selectedProfileId = null,
                        importError = importError,
                        connectionSnapshot = snapshot,
                        registrationInProgress = false,
                        registrationProgress = null,
                        registrationCurrent = 0,
                        registrationTotal = 0,
                        cooldownRemainingMs = 0,
                        actions = WarpProfileActions(
                            onGenerate = {},
                            onCancelGenerate = {},
                            onImport = { false },
                            onSelect = {},
                            onEdit = { false },
                            onDelete = {},
                        ),
                    )
                }
            }
        }

        onNodeWithText("Состояние: подключён, handshake подтверждён").assertDoesNotExist()
        onNodeWithText("Профиль туннеля: Verified profile").assertDoesNotExist()
        onNodeWithText("Подключить").assertDoesNotExist()
        onNodeWithText("Отключить").assertDoesNotExist()
        snapshot = snapshot.copy(peerHandshakeConfirmed = false, errorMessage = "Connection diagnostic")
        waitForIdle()
        onNodeWithText("Состояние: подключён").assertDoesNotExist()
        onNodeWithText("Connection diagnostic\nImport fallback").assertIsDisplayed()
        importError = "Connection diagnostic"
        waitForIdle()
        onNodeWithText("Connection diagnostic").assertIsDisplayed()
        onNodeWithText("Connection diagnostic\nImport fallback").assertDoesNotExist()
        snapshot = snapshot.copy(errorMessage = null)
        importError = null
        waitForIdle()
        onNodeWithText("Connection diagnostic").assertDoesNotExist()
        onNodeWithText("Отключить").assertDoesNotExist()
    }

    private fun diagnosticSubscriptions(mainProfileJson: String): List<DesktopSubscriptionGroup> {
        val secondaryJson = profileJson(listOf("chain.example"))
        val errorCodes = listOf(
            "tls_certificate",
            "timeout",
            "dns",
            "http",
            "no_profiles",
            "body_too_large",
            "invalid_url",
            "future_code",
        )
        return listOf(
            DesktopSubscriptionGroup(
                id = "chain-source",
                name = "Chain source",
                url = "https://chain.example/sub",
                lastUpdated = 1_700_000_000_000,
                lastAttemptAt = 1_700_000_060_000,
                serverCount = 2,
                bytesUsed = 2L * 1024L * 1024L,
                expiryDate = 1_800_000_000,
                userOrder = 0,
                profiles = listOf(
                    DesktopSubscriptionProfile("main-profile", "Main profile", mainProfileJson),
                    DesktopSubscriptionProfile("chain-profile", "Chain profile", secondaryJson),
                ),
            ),
        ) + errorCodes.mapIndexed { index, code ->
            DesktopSubscriptionGroup(
                id = "source-$code",
                name = "Source $code",
                url = "https://$code.example/sub",
                allowInsecureTls = code == "future_code",
                lastUpdated = if (code == "no_profiles") 0 else 1_700_000_000_000,
                lastAttemptAt = 1_700_000_060_000,
                lastRefreshErrorCode = code,
                serverCount = if (code == "no_profiles") 0 else 1,
                bytesRemaining = if (code == "timeout") 4L * 1024L * 1024L else 0,
                expiryDate = if (code == "invalid_url") 0 else 1_800_000_000,
                userOrder = index + 1,
            )
        }
    }

    private fun profileJson(hosts: List<String>): String {
        val outbounds = hosts.joinToString(",") { host ->
            """{"type":"vless","server":"$host","server_port":443,"uuid":"00000000-0000-4000-8000-000000000000"}"""
        }
        return """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],"outbounds":[$outbounds]}
        """.trimIndent()
    }
}
