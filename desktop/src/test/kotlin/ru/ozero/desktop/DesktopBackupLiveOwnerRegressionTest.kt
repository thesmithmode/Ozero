package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.enginewarp.draftFromConfig

internal class DesktopBackupLiveOwnerRegressionTest : MainDesktopActionFixture() {
    private val fptnEntered = CountDownLatch(1)
    private val fptnRelease = CountDownLatch(1)
    private val warpEntered = CountDownLatch(1)
    private val warpRelease = CountDownLatch(1)

    override fun createFptnConnection() = FptnDesktopConnection(resolveServerIpv4 = {
        fptnEntered.countDown()
        check(fptnRelease.await(10, TimeUnit.SECONDS))
        throw IOException("fixture resolver cancelled")
    })

    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ ->
            warpEntered.countDown()
            check(warpRelease.await(10, TimeUnit.SECONDS))
            DesktopWarpConnection.StartupOutcome.Failed(IOException("fixture failed before allocation"))
        },
    )

    private val noDialogs = object : DesktopBackupDialogLauncher {
        override fun chooseBackupFile(save: Boolean): File? = error("A busy operation must not open a file")
        override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
    }

    @Test
    fun `backup and cached selection fail closed during a live FPTN start before UI observation`() {
        val token = FptnDesktopToken(1, "fixture-user", "fixture-password", emptyList())
        val server = FptnDesktopServer("Fixture", "192.0.2.10", 443, "fingerprint", null)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            val attempt = fptnConnection.connectEgressAsync(token, server, "fixture.invalid")
            try {
                assertTrue(fptnEntered.await(5, TimeUnit.SECONDS))
                assertEquals(DesktopVpnController.State.STOPPED, fptnSnapshot.state)
                assertFalse(fptnSnapshot.operationPending)
                assertTrue(fptnConnection.snapshot().operationPending)
                assertTrue(backupImportBlocked)
                assertTrue(cachedSingboxSelectionBlocked(includeLive = true))
                importDesktopBackupCategories(setOf(BackupCategory.CORE))
                assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
                assertFalse(desktopBackupBusy)
                assertTrue(cancelEngineStart("FPTN"))
            } finally {
                fptnRelease.countDown()
            }
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            assertFalse(backupImportBlocked)
        }
    }

    @Test
    fun `a pending WARP owner cannot be edited through a stale stopped snapshot`() {
        val slot = localWarpSlot("Before")
        with(desktop) {
            warpProfiles = listOf(slot)
            warpProfileStore.save(warpProfiles)
            saveWarpProfileSelection(slot.id)
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = { error("A busy profile must not open the picker") })
            val attempt = warpConnection.connect(slot.profile, slot.name)
            try {
                assertTrue(warpEntered.await(5, TimeUnit.SECONDS))
                assertFalse(warpConnectionSnapshot.operationPending)
                assertTrue(warpConnection.snapshot().operationPending)
                importWarpProfile()
                assertTrue(warpProfileError.orEmpty().contains("импортом профиля"))
                assertFalse(editWarpProfile(draftFromConfig(slot.profile.config, slot.id, "Incorrect")))
                deleteWarpProfile(slot.id)
                val saved = warpProfileStore.load().single()
                assertEquals(slot.id, saved.id)
                assertEquals(slot.name, saved.name)
                assertEquals(slot.profile.runtimeConfig(), saved.profile.runtimeConfig())
            } finally {
                warpRelease.countDown()
            }
            attempt.get(5, TimeUnit.SECONDS)
            assertTrue(editWarpProfile(draftFromConfig(slot.profile.config, slot.id, "After failure")))
            assertEquals(listOf("After failure"), warpProfileStore.load().map { it.name })
        }
    }

    @Test
    fun `backup cannot open while gfVPN refresh or registration is active or after coordinator shutdown`() {
        with(desktop) {
            backupDialogLauncher = noDialogs
            gfVpnBusy = true
            importDesktopBackup()
            assertFalse(desktopBackupBusy)
            assertTrue(backupImportBlocked)
            gfVpnBusy = false
            val registration = Job()
            try {
                warpRegistrationJob = registration
                importDesktopBackup()
                assertTrue(backupImportBlocked)
                assertFalse(desktopBackupBusy)
            } finally {
                registration.cancel()
            }
            assertFalse(backupImportBlocked)
            autoConnectCoordinator.close()
            assertTrue(backupImportBlocked)
            importDesktopBackup()
            assertFalse(desktopBackupBusy)
        }
    }

    @Test
    fun `a competing backup started from the modal password prompt is not replaced`() {
        val path = Files.writeString(home.resolve("backup"), "prior")
        val password = "fixture-only-password".toCharArray()
        with(desktop) {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return path.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertTrue(confirm)
                    desktopBackupBusy = true
                    return password
                }
            }
            exportDesktopBackup(setOf(BackupCategory.GFVPN))
            assertTrue(desktopBackupBusy)
            assertTrue(password.all { it == '\u0000' })
            assertEquals("prior", Files.readString(path))
            desktopBackupBusy = false
        }
    }
}
