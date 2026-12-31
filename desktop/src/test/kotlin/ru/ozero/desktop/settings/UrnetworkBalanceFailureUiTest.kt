package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopBalance
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad

@OptIn(ExperimentalTestApi::class)
internal class UrnetworkBalanceFailureUiTest {
    @Test
    fun failedBalanceRefreshHidesStaleDetailsAndRecoveryRestoresFreshData() = runComposeUiTest {
        val loaded = UrnetworkDesktopBalance(1_048_576, 2_097_152, 524_288, 3_670_016, false)
        var services by mutableStateOf(
            UrnetworkDesktopServices(
                selectedLocation = null,
                balance = loaded,
                balanceLoad = UrnetworkServiceLoad.READY,
                locationLoad = UrnetworkServiceLoad.READY,
            ),
        )
        var connection by mutableStateOf(UrnetworkDesktopConnection.State.CONNECTED)
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp)) {
                    UrnetworkDesktopSettingsScreen(
                        connection = UrnetworkDesktopConnection.Snapshot(connection, null),
                        runtimeSupported = true,
                        services = services,
                    )
                }
            }
        }
        val available = DesktopStrings.get("urnetwork_balance_available", "en")
        val error = DesktopStrings.get("urnetwork_balance_error", "en", DesktopStrings.get("error_generic", "en"))
        val disconnected = DesktopStrings.get("urnetwork_balance_empty", "en")
        assertEquals(2, onAllNodesWithText(available).fetchSemanticsNodes().size)
        onNodeWithText(error).assertDoesNotExist()

        runOnIdle { services = services.copy(balance = loaded.copy(stale = true)) }
        onNodeWithText(error).assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(available).fetchSemanticsNodes().size)
        onNodeWithText(disconnected).assertDoesNotExist()

        runOnIdle { services = services.copy(balance = null, balanceLoad = UrnetworkServiceLoad.ERROR) }
        onNodeWithText(error).assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(available).fetchSemanticsNodes().size)
        onNodeWithText(disconnected).assertDoesNotExist()

        runOnIdle { services = services.copy(balance = loaded, balanceLoad = UrnetworkServiceLoad.READY) }
        assertEquals(2, onAllNodesWithText(available).fetchSemanticsNodes().size)
        onNodeWithText(error).assertDoesNotExist()

        runOnIdle {
            services = services.copy(balance = loaded.copy(stale = true))
            connection = UrnetworkDesktopConnection.State.STOPPED
        }
        onNodeWithText(disconnected).assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(available).fetchSemanticsNodes().size)
        onNodeWithText(error).assertDoesNotExist()
    }
}
