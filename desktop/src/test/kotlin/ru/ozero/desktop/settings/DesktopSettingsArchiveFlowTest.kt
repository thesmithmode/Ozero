package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopBackupScreen
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsArchiveFlowTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a failed archive password leaves the profile unchanged and retry restores the chosen MASQUE transport`() =
        runComposeUiTest {
            val archive = directory.resolve("settings.ozbk")
            val file = directory.resolve("masque.json")
            val store = DesktopMasqueProfileStore(file)
            val profile = MasqueProfile.parse(
                """{"private_key":"test","endpoint_pub_key":"test","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                    """"ipv6":"2001:db8::2","id":"test-account","access_token":"fake-token"}""",
            )
            store.save(DesktopMasqueSettings(profile))
            var settings by mutableStateOf(store.load())
            var showBackup by mutableStateOf(false)
            var busy by mutableStateOf(false)
            var message by mutableStateOf<String?>(null)
            val password = "local-test-password"
            var attempt = "incorrect-password"
            val export = "Экспортировать настройки в зашифрованную копию"
            val restore = "Импортировать настройки из зашифрованной копии"
            fun persist(transport: MasqueTransport) {
                store.save(settings.copy(transport = transport))
                settings = DesktopMasqueProfileStore(file).load()
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.4f)) {
                    OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                        Box(Modifier.size(420.dp, 720.dp)) {
                            if (showBackup) {
                                DesktopBackupScreen(
                                    message = message,
                                    busy = busy,
                                    onExport = {
                                        val data = DesktopBackupData(
                                            DesktopUserPreferences(), emptyList(),
                                            masqueProfileJson = settings.profile?.exportJson(),
                                            masqueTransport = settings.transport.name,
                                        )
                                        DesktopBackupArchive.write(archive, data, password.toCharArray())
                                        message = "Копия сохранена"
                                    },
                                    onImport = {
                                        message = try {
                                            val data = DesktopBackupArchive.read(archive, attempt.toCharArray())
                                            store.save(
                                                DesktopMasqueSettings(
                                                    MasqueProfile.parse(requireNotNull(data.masqueProfileJson)),
                                                    MasqueTransport.valueOf(data.masqueTransport),
                                                ),
                                            )
                                            settings = store.load()
                                            "Настройки восстановлены"
                                        } catch (_: IOException) {
                                            "Не удалось открыть копию"
                                        }
                                    },
                                )
                            } else {
                                DesktopMasqueSettingsScreen(
                                    registered = settings.profile != null, transport = settings.transport,
                                    autoEnabled = false, canClear = false, active = false, busy = false,
                                    error = null, onRegister = { error("Registration was not requested") },
                                    onClear = {}, onTransport = ::persist, onAutoEnabled = {},
                                )
                            }
                        }
                    }
                }
            }
            onNodeWithText("HTTP/2").performScrollTo().performClick()
            onNodeWithText("HTTP/2").assertIsSelected()
            showBackup = true
            busy = true
            onNodeWithTag("desktop-backup-progress").performScrollTo().assertIsDisplayed()
            onNodeWithText("Обработка резервной копии…").assertIsNotEnabled()
            onNodeWithText(restore).assertIsNotEnabled()
            busy = false
            onNodeWithText(export).performScrollTo().performClick()
            onNodeWithText("Копия сохранена").performScrollTo().assertIsDisplayed()
            assertTrue(Files.size(archive) > 0)
            showBackup = false
            onNodeWithText("HTTP/3").performScrollTo().performClick()
            onNodeWithText("HTTP/3").assertIsSelected()
            showBackup = true
            onNodeWithText(restore).performScrollTo().performClick()
            onNodeWithText("Заменить текущие настройки?").assertIsDisplayed()
            onNodeWithText("Продолжить импорт").performClick()
            onNodeWithText("Не удалось открыть копию").performScrollTo().assertIsDisplayed()
            assertEquals(MasqueTransport.H3, store.load().transport)
            attempt = password
            onNodeWithText(restore).performScrollTo().performClick()
            onNodeWithText("Заменить текущие настройки?").assertIsDisplayed()
            onNodeWithText("Продолжить импорт").performClick()
            onNodeWithText("Настройки восстановлены").performScrollTo().assertIsDisplayed()
            showBackup = false
            onNodeWithText("HTTP/2").performScrollTo().assertIsSelected()
            val restored = DesktopMasqueProfileStore(file).load()
            assertEquals(MasqueTransport.H2, restored.transport)
            assertEquals(profile.exportJson(), restored.profile?.exportJson())
        }

    @Test
    fun `editing a subscription survives unavailable storage and persists only the confirmed source`() =
        runComposeUiTest {
            val file = directory.resolve("sources.json")
            val store = DesktopSubscriptionStore(file)
            val initial = DesktopSubscriptionGroup(
                id = "source-a", name = "Начальный", url = "https://a.example/list", autoUpdate = false,
            )
            store.save(listOf(initial))
            var groups by mutableStateOf(store.load())
            var available by mutableStateOf(true)
            var refreshing by mutableStateOf<String?>(null)
            var edits = 0
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.35f)) {
                    OzeroDesktopTheme {
                        Box(Modifier.size(380.dp, 720.dp)) {
                            SingboxProfileSettingsScreen(
                                profile = null, profileId = null, savedProfileId = null,
                                importError = null, preferencesError = null,
                                connectionSnapshot = SingboxDesktopConnection.Snapshot(
                                    state = DesktopVpnController.State.STOPPED, operationPending = false,
                                    disconnecting = false, errorMessage = null,
                                ),
                                subscriptionState = SingboxSubscriptionState(
                                    subscriptions = groups, subscriptionStoreAvailable = available,
                                    refreshingSubscriptionId = refreshing,
                                ),
                                subscriptionActions = SingboxSubscriptionActions(
                                    onEditSubscription = { id, name, url ->
                                        edits++
                                        store.save(
                                            groups.map { if (it.id == id) it.copy(name = name, url = url) else it },
                                        )
                                        groups = DesktopSubscriptionStore(file).load()
                                    },
                                ),
                                onImport = {}, onSaveSelection = {},
                            )
                        }
                    }
                }
            }
            fun action(text: String) = onNode(hasClickAction() and hasText(text))
            fun editField(label: String, value: String) {
                onNode(hasText(label) and hasSetTextAction()).performScrollTo().performTextReplacement(value)
            }
            action("Изменить").performScrollTo().performClick()
            editField("Название", "Отменённое изменение")
            action("Отменить изменение").performScrollTo().performClick()
            assertEquals(initial, store.load().single())
            action("Изменить").performScrollTo().performClick()
            editField("Название", "  Новый источник  ")
            editField("URL подписки", "  https://b.example/catalog  ")
            refreshing = initial.id
            action("Сохранить подписку").assertIsNotEnabled()
            refreshing = null
            available = false
            action("Сохранить подписку").assertIsNotEnabled()
            assertEquals(0, edits)
            available = true
            action("Сохранить подписку").performScrollTo().assertIsEnabled().performClick()
            action("Добавить подписку").assertIsNotEnabled()
            assertEquals(1, edits)
            val saved = DesktopSubscriptionStore(file).load().single()
            assertEquals(initial.copy(name = "Новый источник", url = "https://b.example/catalog"), saved)
            action("Изменить").performScrollTo().performClick()
            onNode(hasSetTextAction() and hasText(saved.url)).performScrollTo().assertIsDisplayed()
        }

    @Test
    fun `an invalid resolver leaves saved DNS intact and the corrected multiline draft restores after restart`() =
        runComposeUiTest {
            val file = directory.resolve("masterdns.json")
            val store = DesktopMasterDnsConfigStore(file)
            val original = DesktopMasterDnsConfig("enabled = true", listOf("192.0.2.1"))
            store.save(original)
            var config by mutableStateOf(store.load())
            var error by mutableStateOf<String?>(null)
            var mounted by mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.4f)) {
                    OzeroDesktopTheme {
                        Box(Modifier.size(360.dp, 720.dp)) {
                            if (mounted) {
                                DesktopMasterDnsSettingsScreen(
                                    configToml = config.configToml, resolvers = config.resolvers,
                                    autoEnabled = false, error = error,
                                    state = DesktopVpnController.State.STOPPED, operationPending = false,
                                    onSave = { toml, resolvers ->
                                        try {
                                            store.save(DesktopMasterDnsConfig(toml, resolvers))
                                            config = store.load()
                                            error = null
                                        } catch (_: IllegalArgumentException) {
                                            error = "Проверьте адрес резолвера"
                                        }
                                    },
                                    onAutoEnabled = {}, onConnect = { error("No live connection expected") },
                                    onDisconnect = {},
                                )
                            }
                        }
                    }
                }
            }
            val resolver = "DNS-резолверы (по одному на строку)"
            fun change(text: String) {
                onNode(hasSetTextAction() and hasText(resolver)).performScrollTo().performTextReplacement(text)
            }
            change("not a resolver")
            onNodeWithText("Сохранить конфигурацию").performScrollTo().performClick()
            onNodeWithText("Проверьте адрес резолвера").performScrollTo().assertIsDisplayed()
            onNodeWithText("Подключить MasterDNS").assertIsNotEnabled()
            assertEquals(original, store.load())
            change(" 192.0.2.3 \n\n 198.51.100.4 ")
            onNodeWithText("Сохранить конфигурацию").performScrollTo().performClick()
            onNodeWithText("Проверьте адрес резолвера").assertDoesNotExist()
            mounted = false
            waitForIdle()
            config = DesktopMasterDnsConfigStore(file).load()
            mounted = true
            onNodeWithText("Подключить MasterDNS").performScrollTo().assertIsEnabled()
            onNodeWithText("Сохранить конфигурацию").performScrollTo().assertIsNotEnabled()
            onNode(hasSetTextAction() and hasText("192.0.2.3\n198.51.100.4")).performScrollTo().assertIsDisplayed()
            assertEquals(original.configToml, config.configToml)
            assertFalse(config.resolvers.contains("not a resolver"))
        }
}
