package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class MainBackupGuardBoundaryTest : MainDesktopActionFixture() {
    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(AutoCloseable {}) },
    )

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
    fun `restore refuses each pending owner before opening a file`() {
        with(desktop) {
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
            backupDialogLauncher = noDialogs
            val changes: List<() -> Unit> = listOf(
                { desktopBackupBusy = true },
                { refreshingSubscriptionId = "source" },
                { autoConnectPending = true },
            )
            changes.forEach { change ->
                desktopBackupBusy = false
                refreshingSubscriptionId = null
                autoConnectPending = false
                desktopBackupMessage = null
                change()
                importDesktopBackup()
                assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            }
            desktopBackupBusy = false
            refreshingSubscriptionId = null
            autoConnectPending = false
        }
    }
}
