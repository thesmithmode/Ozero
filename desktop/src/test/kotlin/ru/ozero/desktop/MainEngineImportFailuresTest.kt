package ru.ozero.desktop

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class MainEngineImportFailuresTest : MainDesktopActionFixture() {
    @Test
    fun `FPTN rechecks the number of bytes read if the selected file grows`() {
        val tokenFile = home.resolve("growing-token.txt").toFile()
        RandomAccessFile(tokenFile, "rw").use { it.setLength(MAX_FPTN_TOKEN_BYTES + 1) }
        val staleSize = object : File(tokenFile.absolutePath) {
            override fun length() = 32L
        }
        with(desktop) {
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { staleSize })
            importFptnToken()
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
            val before = checkNotNull(selectedFptnServer)
            ui = DesktopAppUiOverrides(chooseFptnTokenFile = { denied })
            importFptnToken()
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
