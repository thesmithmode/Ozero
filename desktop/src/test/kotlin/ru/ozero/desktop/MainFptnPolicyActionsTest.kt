package ru.ozero.desktop

import java.io.RandomAccessFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainFptnPolicyActionsTest : MainDesktopActionFixture() {
    @Test
    fun `token error follows language changes without exposing token`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertFalse(saveFptnTokenText("fptn:!"))
            assertEquals("Не удалось прочитать токен FPTN.", fptnImportError)
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_invalid", tag), fptnImportError)
                assertFalse(checkNotNull(fptnImportError).contains("fptn:!"))
            }
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertEquals("Не удалось прочитать токен FPTN.", fptnImportError)
        }
    }

    @Test
    fun `server selection cannot change during startup or backup restoration`() {
        val first = FptnDesktopServer("First", "first.example", 443, "first-fingerprint", null)
        val second = FptnDesktopServer("Second", "second.example", 443, "second-fingerprint", null)
        with(desktop) {
            fptnToken = FptnDesktopToken(1, "user", "password", listOf(first, second))
            selectFptnServer(first)
            val saved = userPreferences
            val idle = fptnSnapshot
            fptnSnapshot = idle.copy(state = State.STARTING, operationPending = true)
            selectFptnServer(second)
            assertEquals(first, selectedFptnServer)
            assertEquals(saved, userPreferences)
            assertFalse(fptnServerPreferenceError.isNullOrBlank())
            fptnSnapshot = idle
            desktopBackupRestoring = true
            selectFptnServer(second)
            assertEquals(first, selectedFptnServer)
            assertEquals(saved.fptnServerId, preferencesStore.load().fptnServerId)
            desktopBackupRestoring = false
            selectFptnServer(second)
            assertEquals(second, selectedFptnServer)
            assertEquals(FptnDesktopServerSelection.serverId(second), preferencesStore.load().fptnServerId)
            assertNull(fptnServerPreferenceError)
        }
    }

    @Test
    fun `Auto is persisted without pinning the first server and cannot change during startup`() {
        val first = FptnDesktopServer("First", "first.example", 443, "first-fingerprint", null)
        val second = FptnDesktopServer("Second", "second.example", 443, "second-fingerprint", null)
        with(desktop) {
            fptnToken = FptnDesktopToken(1, "user", "password", listOf(first, second))
            selectFptnServer(second)
            assertEquals(listOf(second), fptnServerCandidates)
            val idle = fptnSnapshot
            fptnSnapshot = idle.copy(state = State.STARTING, operationPending = true)
            selectAutomaticFptnServer()
            assertEquals(listOf(second), fptnServerCandidates)
            fptnSnapshot = idle
            selectAutomaticFptnServer()
            assertEquals(listOf(first, second), fptnServerCandidates)
            assertNull(preferencesStore.load().fptnServerId)
            assertEquals(first, selectedFptnServer)
            assertNull(fptnServerPreferenceError)
        }
    }

    @Test
    fun `failed token write preserves the current server and permits a retry`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val saved = checkNotNull(fptnRawToken)
            val server = selectedFptnServer
            blockWrites(DesktopPaths.current.fptnToken()) {
                assertFalse(saveFptnTokenText(saved))
                assertEquals("Не удалось сохранить токен FPTN.", fptnImportError)
                assertEquals(saved, fptnRawToken)
                assertEquals(server, selectedFptnServer)
            }
            assertEquals(saved, fptnTokenStore.load()?.rawToken)
            assertTrue(saveFptnTokenText(saved))
            assertNull(fptnImportError)
            assertEquals(server, selectedFptnServer)
        }
    }

    @Test
    fun `pasted token validates before replacement and restores the server after save`() {
        saveLocalFptnToken()
        with(desktop) {
            val saved = checkNotNull(fptnTokenStore.load())
            val server = checkNotNull(selectedFptnServer)
            for (invalid in listOf("", "   ", "other:invalid", "fptn:!", "я".repeat(1_048_577))) {
                assertFalse(saveFptnTokenText(invalid))
                assertFalse(fptnImportError.isNullOrBlank())
                assertEquals(server, selectedFptnServer)
                assertTrue(saved.rawToken == fptnTokenStore.load()?.rawToken)
            }
            fptnTokenStore.clear()
            assertTrue(saveFptnTokenText("  " + saved.rawToken + "  "))
            assertNull(fptnImportError)
            assertEquals(server, selectedFptnServer)
            assertTrue(saved.rawToken == fptnTokenStore.load()?.rawToken)
        }
    }

    @Test
    fun `cancel and unreadable imports preserve the selected FPTN server and token`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val server = checkNotNull(selectedFptnServer)
            val stored = checkNotNull(fptnRawToken)
            val file = home.resolve("import.txt").toFile()
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { null })
            importFptnToken()
            assertNull(fptnImportError)
            ui = ui.copy(chooseFptnTokenFile = { file })
            file.writeText("other:invalid")
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Поддерживаются токены fptn: и fptnb:.", fptnImportError)
            file.writeText("fptn:!")
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Не удалось прочитать токен FPTN.", fptnImportError)
            RandomAccessFile(file, "rw").use { it.setLength(MAX_FPTN_TOKEN_BYTES + 1) }
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Файл токена слишком большой.", fptnImportError)
            assertEquals(server, selectedFptnServer)
            assertTrue(stored == fptnRawToken && stored == fptnTokenStore.load()?.rawToken)
        }
    }

    @Test
    fun `successful import trims the token resolves its server and clears stale errors`() {
        val state = desktop
        saveLocalFptnToken()
        with(state) {
            val saved = checkNotNull(fptnTokenStore.load())
            fptnTokenStore.clear()
            val file = home.resolve("import.txt").toFile().apply { writeText("  ${saved.rawToken}\n") }
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { file })
            fptnImportError = "Previous import"
            fptnServerPreferenceError = "Previous selection"
            assertFalse(desktopEngineReadiness.fptnConfigured)
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertNull(fptnImportError)
            assertNull(fptnServerPreferenceError)
            assertTrue(desktopEngineReadiness.fptnConfigured)
            assertEquals(saved.token.servers.single(), selectedFptnServer)
            assertTrue(saved.rawToken == fptnRawToken && saved.rawToken == fptnTokenStore.load()?.rawToken)
        }
    }

    @Test
    fun `disconnect respects pending standalone work and resets the chained ByeDPI owner`() {
        with(desktop) {
            byeDpiOperationPending = true
            byeDpiState = State.STARTING
            val generation = desktopIpMetadataRequestGeneration.get()
            disconnectByeDpi()
            assertEquals(generation + 1L, desktopIpMetadataRequestGeneration.get())
            assertTrue(byeDpiOperationPending)
            assertEquals(State.STARTING, byeDpiState)
            byeDpiOperationPending = false
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(engineId = "byedpi-singbox")
            disconnectByeDpi()
            awaitUi { byeDpiState == State.STOPPED }
            assertFalse(byeDpiOperationPending)
            assertEquals(generation + 2L, desktopIpMetadataRequestGeneration.get())
        }
    }
}
