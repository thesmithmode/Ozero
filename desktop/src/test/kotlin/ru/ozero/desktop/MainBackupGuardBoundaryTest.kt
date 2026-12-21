package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class MainBackupGuardBoundaryTest : MainDesktopActionFixture() {
    private val noDialogs = object : DesktopBackupDialogLauncher {
        override fun chooseBackupFile(save: Boolean): File? = error("Unexpected file dialog")
        override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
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
                importDesktopBackup()
                assertEquals("Перед восстановлением отключите все VPN-сеансы.", desktopBackupMessage)
                assertFalse(desktopBackupBusy)
            }
        }
    }
}
