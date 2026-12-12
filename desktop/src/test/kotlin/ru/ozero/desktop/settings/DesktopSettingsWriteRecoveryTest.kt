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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsWriteRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `SNI validation and write failure preserve the draft until a successful retry and restart`() = runComposeUiTest {
        val path = directory.resolve("preferences.properties")
        val initial = DesktopUserPreferences(fptnSniDomain = "old.example", colorMode = DesktopColorMode.LIGHT)
        DesktopPreferencesStore(path).save(initial)
        var preferences = DesktopPreferencesStore(path).load()
        var editor by mutableStateOf(DesktopFptnSniSettings.restoredEditorState(preferences))
        var busy by mutableStateOf(false)
        val server = FptnDesktopServer("Node", "node.example", 443, "fingerprint", "US")
        fun save(domain: String) {
            val result = DesktopFptnSniSettings.save(DesktopPreferencesStore(path), preferences, domain)
            val updated = result.preferences
            if (updated != null) {
                preferences = updated
                editor = DesktopFptnSniSettings.restoredEditorState(updated)
            } else {
                editor = editor.copy(error = result.error)
            }
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                    Box(Modifier.size(340.dp, 680.dp)) {
                        FptnDesktopSettingsScreen(
                            servers = listOf(server),
                            selectedServer = server,
                            sniEditorState = editor,
                            sniEditorActions = FptnSniEditorUiActions(
                                onChange = { editor = editor.copy(draft = it, error = null) },
                                onSave = { save(editor.draft) },
                                onReset = { save(DEFAULT_FPTN_SNI_DOMAIN) },
                            ),
                            state = DesktopVpnController.State.STOPPED,
                            operationPending = busy,
                            failure = null,
                            importError = null,
                            onImport = {}, onSelectServer = {}, onConnect = {}, onDisconnect = {},
                        )
                    }
                }
            }
        }
        val field = onNode(hasSetTextAction())
        val submit = onNodeWithText("Сохранить SNI")
        field.performScrollTo().performTextReplacement("bad..example")
        submit.performScrollTo().performClick()
        onNodeWithText("Укажите корректный домен SNI.").performScrollTo().assertIsDisplayed()
        assertEquals(initial, DesktopPreferencesStore(path).load())

        field.performScrollTo().performTextReplacement("next.example")
        busy = true
        onNodeWithText("SNI-домен").assertIsNotEnabled()
        submit.assertIsNotEnabled()
        busy = false
        val backup = Files.move(path, directory.resolve("previous"))
        Files.createDirectory(path)
        submit.performScrollTo().assertIsEnabled().performClick()
        onNodeWithText("Не удалось сохранить домен SNI.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("next.example").assertExists()
        assertEquals(initial, DesktopPreferencesStore(backup).load())
        Files.delete(path)
        Files.move(backup, path)
        submit.performScrollTo().performClick()
        submit.assertIsNotEnabled()
        val saved = DesktopPreferencesStore(path).load()
        assertEquals(initial.copy(fptnSniDomain = "next.example"), saved)
        editor = DesktopFptnSniSettings.restoredEditorState(saved)
        onNodeWithText("По умолчанию").performScrollTo().performClick()
        onNodeWithText("По умолчанию").assertIsNotEnabled()
        assertEquals(initial.copy(fptnSniDomain = DEFAULT_FPTN_SNI_DOMAIN), DesktopPreferencesStore(path).load())
    }

    @Test
    fun `WARP editor validates corrected fields and reopens the persisted profile at large scale`() = runComposeUiTest {
        val file = directory.resolve("profiles.json")
        val original = slot()
        DesktopWarpProfileStore(file).save(listOf(original))
        var profiles by mutableStateOf(DesktopWarpProfileStore(file).load())
        val runtime = DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.CONNECT_READY,
            platform = DesktopWarpPlatform.WINDOWS_X64,
            missingRequirements = emptyList(),
            connectionUnavailableReason = "",
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.35f)) {
                OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                    Box(Modifier.size(460.dp, 740.dp)) {
                        WarpProfileSettingsScreen(
                            runtimeSupport = runtime,
                            profiles = profiles, selectedProfileId = original.id, importError = null,
                            connectionSnapshot = DesktopWarpConnection.Snapshot(
                                state = DesktopWarpConnection.State.STOPPED, operationPending = false,
                                errorMessage = null, activeProfileName = null,
                                peerHandshakeConfirmed = false, receivedBytes = null, sentBytes = null,
                            ),
                            registrationInProgress = false, registrationProgress = null,
                            registrationCurrent = 0, registrationTotal = 0, cooldownRemainingMs = 0,
                            actions = WarpProfileActions(
                                onGenerate = {}, onCancelGenerate = {}, onImport = {}, onConnect = {},
                                onDisconnect = {}, onCreateCopy = {}, onSelect = {}, onRename = { _, _ -> },
                                onEdit = { draft ->
                                    val next = editDesktopWarpProfile(profiles.single(), draft)
                                    if (next != null) {
                                        DesktopWarpProfileStore(file).save(listOf(next))
                                        profiles = DesktopWarpProfileStore(file).load()
                                    }
                                    next != null
                                },
                                onDelete = {},
                            ),
                        )
                    }
                }
            }
        }
        fun open() = onNodeWithText("Изменить").performScrollTo().performClick()
        fun replace(tag: String, value: String) {
            onNodeWithTag("warp_edit_$tag").performScrollTo().performTextReplacement(value)
        }
        open()
        replace("name", "Дорожный профиль")
        replace("mtu", "oops")
        replace("dns", "192.0.2.1, 192.0.2.2")
        replace("keepalive", "41")
        onNodeWithText("Сохранить").performClick()
        onNodeWithText("Проверьте значения и сохранение профиля.").assertIsDisplayed()
        assertEquals(original.name, DesktopWarpProfileStore(file).load().single().name)
        replace("mtu", "1360")
        onNodeWithText("Сохранить").performClick()
        onNodeWithTag("warp_edit_name").assertDoesNotExist()
        val saved = DesktopWarpProfileStore(file).load().single()
        assertEquals(original.id, saved.id)
        assertEquals("Дорожный профиль", saved.name)
        assertEquals(1360, saved.profile.config.mtu)
        assertEquals(41, saved.profile.config.keepaliveSeconds)
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), saved.profile.config.dnsServers)
        open()
        onNode(hasTestTag("warp_edit_mtu") and hasText("1360")).performScrollTo().assertIsDisplayed()
        onNode(hasTestTag("warp_edit_keepalive") and hasText("41")).performScrollTo().assertIsDisplayed()
    }

    private fun slot(): DesktopWarpProfileSlot = DesktopWarpProfileSlot(
        id = UUID.randomUUID().toString(),
        name = "Imported",
        profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1
                MTU = 1280
                Jc = 5
                Jmin = 100
                Jmax = 200

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                PersistentKeepalive = 25
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        },
    )
}
