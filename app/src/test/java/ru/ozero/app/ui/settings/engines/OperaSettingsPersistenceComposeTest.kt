package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.activity.ComponentActivity
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaSettingsPersistenceComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rejectedRegionChangeRetainsThePinUntilRetryAndReopeningShowsTheNewSavedChoice() {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val actual = PreferenceDataStoreFactory.create(scope = scope) {
            File(activity.cacheDir, "opera-settings.preferences_pb")
        }
        val store = ControlledStore(actual)
        val repository = SettingsRepositoryImpl(store, mockk())
        val european = OperaProxyServer("DE", "Germany", "europe.example", "192.0.2.1", 443, 24L)
        val asian = OperaProxyServer("JP", "Japan", "asia.example", "192.0.2.2", 443, 12L)
        val catalog = OperaProxyServerCatalog { region ->
            if (region == OperaRegion.EU) listOf(european) else listOf(asian)
        }
        val europe = activity.getString(R.string.opera_region_europe)
        val asia = activity.getString(R.string.opera_region_asia)
        val failure = activity.getString(R.string.desktop_pref_opera)
        try {
            runBlocking { repository.setOperaServerAddress(european.selection) }
            rule.setContent {
                var opened by remember { mutableStateOf(true) }
                OzeroTheme {
                    if (opened) {
                        val model = remember { OperaEngineSettingsViewModel(repository, catalog) }
                        DisposableEffect(model) { onDispose { model.viewModelScope.cancel() } }
                        OperaEngineSettingsScreen(onBack = { opened = false }, viewModel = model)
                    } else {
                        Button(onClick = { opened = true }) { Text("Opera Proxy") }
                    }
                }
            }
            awaitText(european.host)
            rule.onNodeWithText(europe).assertIsSelected()
            val refused = store.nextWrite(reject = true)
            refused.release.complete(Unit)
            rule.onNodeWithText(asia).performScrollTo().performClick()
            waitFor { refused.arrived.isCompleted }
            assertEquals(european.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
            rule.onNodeWithText(europe).assertIsSelected()
            awaitText(failure)
            rule.onNodeWithText(asia).performScrollTo().performClick()
            awaitText(asian.host)
            rule.onNodeWithText(failure).assertDoesNotExist()
            rule.onNodeWithText(asia).assertIsSelected()
            assertEquals(null, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
            rule.onNodeWithText(asian.host).performScrollTo().performClick()
            awaitText(activity.getString(R.string.opera_selected_server, asian.address))
            rule.onNodeWithContentDescription(activity.getString(R.string.settings_back)).performClick()
            rule.onNodeWithText("Opera Proxy").performClick()
            awaitText(asian.host)
            rule.onNodeWithText(asia).assertIsSelected()
            awaitText(activity.getString(R.string.opera_selected_server, asian.address))
            assertEquals(asian.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
            rule.onNodeWithText(failure).assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun laterAutoChoiceOwnsFeedbackAndItsOwnFailureClearsOnlyOnRetry() {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val actual = PreferenceDataStoreFactory.create(scope = scope) {
            File(activity.cacheDir, "opera-feedback.preferences_pb")
        }
        val store = ControlledStore(actual)
        val repository = SettingsRepositoryImpl(store, mockk())
        val generalFailure = activity.getString(R.string.desktop_pref_opera)
        val autoFailure = activity.getString(R.string.desktop_pref_opera_auto)
        val asia = activity.getString(R.string.opera_region_asia)
        val europe = activity.getString(R.string.opera_region_europe)
        val model = OperaEngineSettingsViewModel(repository, OperaProxyServerCatalog { emptyList() })
        try {
            runBlocking { repository.setOperaAutoEnabled(false) }
            rule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = model) } }
            awaitText(activity.getString(R.string.opera_servers_empty))
            val autoLabel = activity.getString(R.string.masque_auto_enabled)
            val toggle = rule.onNode(isToggleable() and hasContentDescription(autoLabel))
            toggle.assertIsOff()
            val older = store.nextWrite(reject = true)
            rule.onNodeWithText(asia).performScrollTo().performClick()
            waitFor { older.arrived.isCompleted }
            val newer = store.nextWrite(reject = false)
            val node = toggle.fetchSemanticsNode()
            assertEquals(Role.Switch, node.config[SemanticsProperties.Role])
            rule.runOnIdle {
                val provider = (checkNotNull(node.root) as ViewRootForTest).view.accessibilityNodeProvider!!
                val info = checkNotNull(provider.createAccessibilityNodeInfo(node.id))
                assertTrue(info.isVisibleToUser && info.isFocusable && info.isCheckable && !info.isChecked)
                assertEquals(1, info.actionList.count { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            older.release.complete(Unit)
            waitFor { newer.arrived.isCompleted }
            rule.onNodeWithText(generalFailure).assertDoesNotExist()
            rule.onNodeWithText(autoFailure).assertDoesNotExist()
            newer.release.complete(Unit)
            waitFor { EngineId.OPERA in model.settings.value.engineAutoPriority }
            toggle.assertIsOn()
            rule.onNodeWithText(europe).assertIsSelected()

            val refused = store.nextWrite(reject = true)
            refused.release.complete(Unit)
            toggle.performClick()
            awaitText(autoFailure)
            toggle.assertIsOn()
            rule.onNodeWithText(generalFailure).assertDoesNotExist()
            toggle.performTouchInput { click(center) }
            waitFor { EngineId.OPERA !in model.settings.value.engineAutoPriority }
            toggle.assertIsOff()
            rule.onNodeWithText(autoFailure).assertDoesNotExist()
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
        }
    }

    private class ControlledStore(private val actual: DataStore<Preferences>) : DataStore<Preferences> by actual {
        class Write(val reject: Boolean) {
            val arrived = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
        }

        private val next = AtomicReference<Write?>()

        fun nextWrite(reject: Boolean): Write = Write(reject).also(next::set)

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            return actual.updateData { current ->
                val value = transform(current)
                next.getAndSet(null)?.let { write ->
                    write.arrived.complete(Unit)
                    write.release.await()
                    if (write.reject) throw IOException("settings commit failed")
                }
                value
            }
        }
    }

    private fun awaitText(text: String) {
        waitFor { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitFor(condition: () -> Boolean) = rule.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
}
