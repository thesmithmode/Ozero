package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopBackupPreview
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
            val profile = archiveMasqueProfile()
            store.save(DesktopMasqueSettings(profile))
            var settings by mutableStateOf(store.load())
            var showBackup by mutableStateOf(false)
            var busy by mutableStateOf(false)
            var message by mutableStateOf<String?>(null)
            val password = "local-test-password"
            var attempt = "incorrect-password"
            val export = "Экспортировать настройки"
            val restore = "Импортировать настройки"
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
                                    onMessageDismissed = { message = null },
                                    busy = busy,
                                    onExport = { categories ->
                                        val data = DesktopBackupData(
                                            DesktopUserPreferences(), emptyList(),
                                            masqueProfileJson = settings.profile?.exportJson(),
                                            masqueTransport = settings.transport.name,
                                            categories = categories,
                                        )
                                        DesktopBackupArchive.write(archive, data, password.toCharArray())
                                        message = "Копия сохранена"
                                    },
                                    onImport = { publish ->
                                        try {
                                            val data = DesktopBackupArchive.read(archive, attempt.toCharArray())
                                            publish(
                                                DesktopBackupPreview(data.categories) { categories ->
                                                    assertTrue(BackupCategory.MASQUE in categories)
                                                    store.save(
                                                        DesktopMasqueSettings(
                                                            MasqueProfile.parse(requireNotNull(data.masqueProfileJson)),
                                                            MasqueTransport.valueOf(data.masqueTransport),
                                                        ),
                                                    )
                                                    settings = store.load()
                                                    message = "Настройки восстановлены"
                                                },
                                            )
                                        } catch (_: IOException) {
                                            message = "Не удалось открыть копию"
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
            exportMasqueArchive(archive, export, restore, { showBackup = it }, { busy = it })
            showBackup = false
            selectHttp3()
            showBackup = true
            restoreMasqueArchive(restore, store) { attempt = password }
            showBackup = false
            assertMasqueRestored(file, profile)
        }

    private fun ComposeUiTest.selectHttp3() {
        onNodeWithText("HTTP/3").performScrollTo().performClick()
        onNodeWithText("HTTP/3").assertIsSelected()
    }

    private fun ComposeUiTest.assertMasqueRestored(file: Path, profile: MasqueProfile) {
        onNodeWithText("HTTP/2").performScrollTo().assertIsSelected()
        val restored = DesktopMasqueProfileStore(file).load()
        assertEquals(MasqueTransport.H2, restored.transport)
        assertEquals(profile.exportJson(), restored.profile?.exportJson())
    }

    private fun archiveMasqueProfile(): MasqueProfile = MasqueProfile.parse(
        """{"private_key":"test","endpoint_pub_key":"test","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
            """"ipv6":"2001:db8::2","id":"test-account","access_token":"fake-token"}""",
    )

    private fun ComposeUiTest.exportMasqueArchive(
        archive: Path,
        export: String,
        restore: String,
        showBackup: (Boolean) -> Unit,
        setBusy: (Boolean) -> Unit,
    ) {
        onNodeWithText("HTTP/2").performScrollTo().performClick()
        onNodeWithText("HTTP/2").assertIsSelected()
        showBackup(true)
        setBusy(true)
        onNodeWithTag("backup-progress").assertIsDisplayed()
        onNodeWithText("Обработка резервной копии…").assertDoesNotExist()
        onNodeWithText(restore).assertDoesNotExist()
        setBusy(false)
        onNodeWithText(export).performScrollTo().performClick()
        mainClock.autoAdvance = false
        onNodeWithText("Продолжить").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Копия сохранена").assertIsDisplayed()
        mainClock.advanceTimeBy(6000)
        mainClock.autoAdvance = true
        waitForIdle()
        assertTrue(Files.size(archive) > 0)
    }

    private fun ComposeUiTest.restoreMasqueArchive(
        restore: String,
        store: DesktopMasqueProfileStore,
        useCorrectPassword: () -> Unit,
    ) {
        mainClock.autoAdvance = false
        onNodeWithText(restore).performScrollTo().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Что восстановить?").assertDoesNotExist()
        onNodeWithText("Не удалось открыть копию").assertIsDisplayed()
        mainClock.advanceTimeBy(6000)
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(MasqueTransport.H3, store.load().transport)
        useCorrectPassword()
        onNodeWithText(restore).performScrollTo().performClick()
        onNodeWithText("Что восстановить?").assertIsDisplayed()
        mainClock.autoAdvance = false
        onNodeWithText("Продолжить").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Настройки восстановлены").assertIsDisplayed()
        mainClock.autoAdvance = true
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
                                importInputs = SingboxImportInputs(
                                    profile = null,
                                    profileId = null,
                                    savedProfileId = null,
                                    importError = null,
                                    preferencesError = null,
                                ),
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
                                        true
                                    },
                                ),
                                onImport = { false }, onSaveSelection = {},
                            )
                        }
                    }
                }
            }
            fun openEdit() {
                onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:${initial.id}")
                onNodeWithTag("singbox-group-menu-${initial.id}").performClick()
                onNodeWithText("Изменить").performClick()
            }
            fun editField(label: String, value: String) {
                onNode(hasText(label) and hasSetTextAction()).performTextReplacement(value)
            }
            openEdit()
            editField("Название", "Отменённое изменение")
            onNodeWithText("Отмена").performClick()
            assertEquals(initial, store.load().single())
            openEdit()
            editField("Название", "  Новый источник  ")
            editField("URL подписки", "  https://b.example/catalog  ")
            refreshing = initial.id
            onNodeWithText("Сохранить подписку").assertIsNotEnabled()
            refreshing = null
            available = false
            onNodeWithText("Сохранить подписку").assertIsNotEnabled()
            assertEquals(0, edits)
            available = true
            onNodeWithText("Сохранить подписку").assertIsEnabled().performClick()
            assertEquals(1, edits)
            val saved = DesktopSubscriptionStore(file).load().single()
            assertEquals(initial.copy(name = "Новый источник", url = "https://b.example/catalog"), saved)
            openEdit()
            onNode(hasSetTextAction() and hasText(saved.url)).assertIsDisplayed()
        }
}
