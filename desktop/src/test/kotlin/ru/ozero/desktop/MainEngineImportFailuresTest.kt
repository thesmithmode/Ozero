package ru.ozero.desktop

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class MainEngineImportFailuresTest : MainDesktopActionFixture() {
    @Test
    fun `FPTN import does not expose arbitrary exception details`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { home.resolve("token.txt").toFile() })
            startFptnTokenImport { error("private-token-data") }
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Не удалось импортировать токен FPTN.", fptnImportError)
            assertFalse(checkNotNull(fptnImportError).contains("private-token-data"))
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_import", tag), fptnImportError)
                assertFalse(checkNotNull(fptnImportError).contains("private-token-data"))
            }
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertEquals("Не удалось импортировать токен FPTN.", fptnImportError)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["selection", "paste", "busy", "cancel"])
    fun `slow FPTN file cannot stall Swing or overwrite later input`(change: String) {
        saveLocalFptnToken()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val before = checkNotNull(fptnTokenStore.load())
            var picks = 0
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = {
                picks++
                home.resolve("alternative.txt").toFile()
            })
            try {
                SwingUtilities.invokeAndWait {
                    startFptnTokenImport {
                        assertFalse(SwingUtilities.isEventDispatchThread())
                        entered.countDown()
                        try {
                            check(release.await(10, TimeUnit.SECONDS))
                            "unrecognized:from-slow-file"
                        } finally {
                            finished.countDown()
                        }
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    importFptnToken()
                    assertEquals(1, picks)
                    importDesktopBackup()
                    assertEquals("Дождитесь завершения импорта FPTN перед восстановлением.", desktopBackupMessage)
                    when (change) {
                        "selection" -> selectedFptnServer = null
                        "paste" -> assertFalse(saveFptnTokenText("fptn:!"))
                        "busy" -> desktopBackupRestoring = true
                        else -> Unit
                    }
                }
                if (change == "cancel") {
                    runBlocking { withTimeout(10_000) { checkNotNull(fptnTokenImportJob).cancelAndJoin() } }
                    assertEquals(0L, finished.count)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(fptnTokenImportJob).join() } }
            val expectedError = when (change) {
                "paste" -> "Не удалось прочитать токен FPTN."
                "busy" -> "Дождитесь завершения операции и отключите FPTN перед заменой токена."
                else -> null
            }
            assertEquals(expectedError, fptnImportError)
            assertEquals(if (change == "selection") null else before.token.servers.single(), selectedFptnServer)
            assertTrue(before.rawToken == fptnTokenStore.load()?.rawToken)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["directory", "bad-encoding"])
    fun `unsupported FPTN file never replaces the working selection`(kind: String) {
        saveLocalFptnToken()
        val picked = if (kind == "directory") {
            home.toFile()
        } else {
            home.resolve("invalid-token.txt").toFile().apply { writeBytes(byteArrayOf(0xC3.toByte(), 0x28)) }
        }
        val expected = if (kind == "directory") {
            "Выберите обычный файл токена FPTN."
        } else {
            "Файл токена FPTN должен использовать UTF-8."
        }
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val original = checkNotNull(fptnTokenStore.load())
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { picked })
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals(expected, fptnImportError)
            assertEquals(original.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(original.token.servers.single(), selectedFptnServer)
        }
    }

    @Test
    fun `FPTN rechecks the number of bytes read if the selected file grows`() {
        val tokenFile = home.resolve("growing-token.txt").toFile()
        RandomAccessFile(tokenFile, "rw").use { it.setLength(MAX_FPTN_TOKEN_BYTES + 1) }
        val staleSize = object : File(tokenFile.absolutePath) {
            override fun length() = 32L
        }
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { staleSize })
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Файл токена слишком большой.", fptnImportError)
            assertNull(fptnTokenStore.load())
            assertFalse(desktopEngineReadiness.fptnConfigured)
        }
    }

    @Test
    fun `unlabelled access failure leaves the existing FPTN selection unchanged`() {
        saveLocalFptnToken()
        val denied = object : File(home.resolve("denied.txt").toString()) {
            override fun length(): Long = throw SecurityException()
        }
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val before = checkNotNull(selectedFptnServer)
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { denied })
            importFptnToken()
            awaitUi { fptnTokenImportJob?.isCompleted == true }
            assertEquals("Не удалось импортировать токен FPTN.", fptnImportError)
            assertEquals(before, selectedFptnServer)
            assertEquals(before, fptnTokenStore.load()?.token?.servers?.single())
        }
    }

    @Test
    fun `WARP registration starting inside the picker cannot select a newly imported profile`() {
        with(desktop) {
            val original = localWarpSlot("Before")
            warpProfiles = listOf(original)
            warpProfileStore.save(warpProfiles)
            saveWarpProfileSelection(original.id)
            val preferences = preferencesStore.load()
            val file = home.resolve("other.conf").toFile().apply { writeText(original.profile.render()) }
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = {
                warpRegistrationInProgress = true
                file
            })

            importWarpProfile()

            assertEquals(listOf(original.id), warpProfiles.map { it.id })
            assertEquals(listOf(original.id), warpProfileStore.load().map { it.id })
            assertEquals(preferences, preferencesStore.load())
            assertEquals("Дождитесь завершения операции и отключите WARP перед импортом профиля.", warpProfileError)
        }
    }

    @Test
    fun `FPTN becoming active in the picker keeps stored token and skips reading the new file`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val before = checkNotNull(fptnTokenStore.load())
            val file = object : File(home.resolve("replacement.txt").toString()) {
                override fun length(): Long = error("Active session must not read a replacement token")
            }
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = {
                fptnSnapshot = fptnSnapshot.copy(state = DesktopVpnController.State.VERIFIED)
                file
            })

            importFptnToken()

            assertEquals("Дождитесь завершения операции и отключите FPTN перед заменой токена.", fptnImportError)
            assertFalse(saveFptnTokenText(before.rawToken))
            assertEquals(before.rawToken, fptnTokenStore.load()?.rawToken)
        }
    }

    @Test
    fun `an unsupported MASQUE runtime releases the pending action without replacing the saved profile`() {
        saveLocalMasqueProfile()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val before = masqueSettings
            val previous = System.setProperty("os.arch", "aarch64")
            try {
                registerMasqueProfile()
                runBlocking { coroutineScope.coroutineContext.job.children.toList().joinAll() }
            } finally {
                if (previous == null) System.clearProperty("os.arch") else System.setProperty("os.arch", previous)
            }
            assertFalse(masqueBusy)
            assertEquals("Не удалось зарегистрировать MASQUE-профиль. Проверьте сеть и журнал.", masqueError)
            assertEquals(before, masqueSettings)
            assertEquals(before.profile?.exportJson(), masqueProfileStore.load().profile?.exportJson())
        }
    }
}
