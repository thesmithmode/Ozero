package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class MainBackupGuardBoundaryTest : MainDesktopActionFixture() {
    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(AutoCloseable {}) },
    )

    override fun createUrnetworkConnection() =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "test")) {
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = true
                override fun exitSignal() = CompletableFuture<Throwable>()
                override fun close() = Unit
            }
        }

    private val noDialogs = object : DesktopBackupDialogLauncher {
        override fun chooseBackupFile(save: Boolean): File? = error("Unexpected file dialog")
        override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
    }

    @Test
    fun `settings projection does not wait for an engine start holding the coordinator lock`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coordinator = desktop.autoConnectCoordinator
        val attempt = coordinator.connect(
            priority = listOf("WARP"),
            eligible = { true },
            allowFallback = false,
            start = {
                started.countDown()
                release.await(15, TimeUnit.SECONDS)
                CompletableFuture.completedFuture<DesktopEngineStartOutcome>(DesktopEngineStartOutcome.Cancelled)
            },
        )
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val projected = CompletableFuture.supplyAsync { desktop.settingsChangeBlocked }
            assertFalse(projected.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        attempt.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `corrupt subscriptions block core export while other categories can be cancelled`() {
        val subscriptions = DesktopPaths.current.subscriptions()
        Files.createDirectories(subscriptions.parent)
        Files.writeString(subscriptions, "{broken")
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            exportDesktopBackup(setOf(BackupCategory.CORE))
            assertEquals(
                "Не удалось прочитать подписки, поэтому резервная копия не создана.",
                desktopBackupMessage,
            )
            assertFalse(desktopBackupBusy)
        }
    }

    @Test
    fun `restore checks the live WARP owner before the UI monitor publishes it`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            val slot = localWarpSlot("Local")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                warpConnection.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
            )
            assertFalse(warpConnectionSnapshot.sessionPresent)
            assertEquals(true, warpConnection.snapshot().sessionPresent)
            importDesktopBackup()
            assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            assertFalse(desktopBackupBusy)
        }
    }

    @Test
    fun `live URnetwork blocks restore before the next UI snapshot`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, urNetworkConnection.connect())
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, urNetworkSnapshot.state)
            assertFalse(settingsChangeBlocked)
            importDesktopBackup()
            assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            assertFalse(desktopBackupBusy)
            urNetworkConnection.disconnect()
            assertFalse(backupImportBlocked)
        }
    }

    @Test
    fun `in flight restore prevents competing MASQUE profile writes`() {
        with(desktop) {
            val active = saveLocalMasqueProfile()
            desktopBackupRestoring = true
            clearMasqueProfile()
            saveMasqueTransport(MasqueTransport.H3)
            assertFalse(masqueBusy)
            assertEquals(active.exportJson(), masqueProfileStore.load().profile?.exportJson())
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
        }
    }

    @Test
    fun `restore refuses each pending owner before opening a file`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            val stopped = connectionSnapshot
            val proxyStopped = proxyConnectionSnapshot
            val fptnStopped = fptnSnapshot
            val warpStopped = warpConnectionSnapshot
            val urStopped = urNetworkSnapshot
            val byeStopped = byeDpiState
            val byePending = byeDpiOperationPending
            val changes: List<() -> Unit> = listOf(
                { connectionSnapshot = stopped.copy(operationPending = true) },
                { connectionSnapshot = stopped.copy(state = DesktopVpnController.State.VERIFIED) },
                { proxyConnectionSnapshot = proxyStopped.copy(operationPending = true) },
                { proxyConnectionSnapshot = proxyStopped.copy(state = DesktopVpnController.State.STARTING) },
                { fptnSnapshot = fptnStopped.copy(operationPending = true) },
                { fptnSnapshot = fptnStopped.copy(state = DesktopVpnController.State.STOPPING) },
                { warpConnectionSnapshot = warpStopped.copy(operationPending = true) },
                { warpConnectionSnapshot = warpStopped.copy(sessionPresent = true) },
                { byeDpiOperationPending = true },
                { byeDpiState = DesktopVpnController.State.VERIFIED },
                { urNetworkSnapshot = urStopped.copy(state = UrnetworkDesktopConnection.State.STARTING) },
                {
                    urNetworkSnapshot = urStopped.copy(
                        state = UrnetworkDesktopConnection.State.FAILED,
                        cleanupPending = true,
                    )
                },
            )
            for (change in changes) {
                connectionSnapshot = stopped
                proxyConnectionSnapshot = proxyStopped
                fptnSnapshot = fptnStopped
                warpConnectionSnapshot = warpStopped
                urNetworkSnapshot = urStopped
                byeDpiState = byeStopped
                byeDpiOperationPending = byePending
                desktopBackupMessage = null
                change()
                assertTrue(settingsChangeBlocked)
                importDesktopBackup()
                assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
                assertFalse(desktopBackupBusy)
            }
        }
    }

    @Test
    fun `restore refuses pending backup subscription and automatic connection work`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = noDialogs
            val changes: List<() -> Unit> = listOf(
                { desktopBackupBusy = true },
                { masqueBusy = true },
                { refreshingSubscriptionId = "source" },
                { autoConnectPending = true },
            )
            changes.forEach { change ->
                desktopBackupBusy = false
                masqueBusy = false
                refreshingSubscriptionId = null
                autoConnectPending = false
                desktopBackupMessage = null
                change()
                importDesktopBackup()
                assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            }
            desktopBackupBusy = false
            masqueBusy = false
            refreshingSubscriptionId = null
            autoConnectPending = false
        }
    }

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `restore waits for WARP file import and can be retried after reading`(
        selectedCategories: Boolean,
        startDuringPassword: Boolean,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val profile = localWarpSlot("Imported").profile
        val password = "secret".toCharArray()
        var fileDialogs = 0
        var passwordDialogs = 0
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            fun startImport() {
                startWarpProfileImport {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    DesktopWarpProfileResult.Parsed(profile)
                }
            }
            fun restore() {
                if (selectedCategories) {
                    importDesktopBackupCategories(setOf(BackupCategory.CORE))
                } else {
                    importDesktopBackup()
                }
            }
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = { home.resolve("Imported.conf").toFile() })
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    assertFalse(save)
                    fileDialogs++
                    return home.resolve("backup").toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertFalse(confirm)
                    passwordDialogs++
                    if (startDuringPassword) startImport()
                    return password
                }
            }
            try {
                if (!startDuringPassword) {
                    SwingUtilities.invokeAndWait { startImport() }
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                }
                SwingUtilities.invokeAndWait { restore() }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertFalse(settingsChangeBlocked)
                assertFalse(desktopBackupBusy)
                assertEquals("Дождитесь завершения импорта WARP перед восстановлением.", desktopBackupMessage)
                assertEquals(if (startDuringPassword) 1 else 0, fileDialogs)
                assertEquals(if (startDuringPassword) 1 else 0, passwordDialogs)
                if (startDuringPassword) assertTrue(password.all { it == '\u0000' })
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(warpProfileImportJob).join() } }
            assertEquals(1, warpProfileStore.load().size)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    fileDialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
            }
            SwingUtilities.invokeAndWait { restore() }
            assertEquals(if (startDuringPassword) 2 else 1, fileDialogs)
        }
    }
}
