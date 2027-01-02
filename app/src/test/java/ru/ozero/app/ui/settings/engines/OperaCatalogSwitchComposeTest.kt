package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaCatalogSwitchComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun switchingRegionsWhileRetryIsPendingCancelsTheOldResultAndKeepsTheNewPin() = verifyCatalogSwitch(false)

    @Test
    fun switchingRegionsWhileRetryIsPendingCancelsTheOldFailureAndKeepsTheNewPin() = verifyCatalogSwitch(true)

    private fun verifyCatalogSwitch(lateFailure: Boolean) {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val actual = PreferenceDataStoreFactory.create(scope = scope) {
            File(activity.cacheDir, "opera-region-$lateFailure.preferences_pb")
        }
        val writes = AtomicInteger()
        val store = object : DataStore<Preferences> by actual {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                writes.incrementAndGet()
                return actual.updateData(transform)
            }
        }
        val repository = SettingsRepositoryImpl(store, mockk())
        val european = OperaProxyServer("DE", "Germany", "europe.example", "192.0.2.1", 443, 24L)
        val asian = OperaProxyServer("JP", "Japan", "asia.example", "192.0.2.2", 443, 12L)
        val catalog = RetryingCatalog(asian)
        val europe = activity.getString(R.string.opera_region_europe)
        val asia = activity.getString(R.string.opera_region_asia)
        val retry = activity.getString(R.string.opera_test_servers)
        val failure = activity.getString(R.string.opera_servers_load_error)
        val selected = activity.getString(R.string.opera_selected_server, european.address)
        try {
            runBlocking { repository.setOperaServerAddress(european.selection) }
            assertNull(runBlocking { actual.data.first()[SettingsKeys.OPERA_REGION] })
            assertEquals(european.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
            val model = OperaEngineSettingsViewModel(repository, catalog)
            try {
                waitFor { model.settings.value.operaServerAddress == european.selection }
                rule.setContent {
                    DisposableEffect(model) { onDispose { model.viewModelScope.cancel() } }
                    OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = model) }
                }
                awaitText(failure)
                awaitText(selected)
                rule.onNodeWithText(europe).assertIsSelected().performClick()
                awaitText(selected)
                assertEquals(european.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
                rule.onNodeWithText(retry).performScrollTo().performClick()
                waitFor { catalog.retryStarted.isCompleted }
                assertEquals(european.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
                rule.onNodeWithText(asia).performScrollTo().performClick()
                awaitText(asian.host)
                assertEquals(2, writes.get())
                waitFor { catalog.retryCancelled.isCompleted }
                rule.onNodeWithText(asia).assertIsSelected()
                rule.onNodeWithText(asian.host).performScrollTo().performClick()
                awaitText(activity.getString(R.string.opera_selected_server, asian.address))
                if (lateFailure) {
                    catalog.oldResult.completeExceptionally(IOException("late catalog failure"))
                } else {
                    catalog.oldResult.complete(listOf(european))
                }
                rule.waitForIdle()
                rule.onNodeWithText(european.host).assertDoesNotExist()
                rule.onNodeWithText(failure).assertDoesNotExist()
                rule.onNodeWithText(asian.host).assertIsSelected()
                assertEquals("AS", runBlocking { actual.data.first()[SettingsKeys.OPERA_REGION] })
                assertEquals(asian.selection, runBlocking { actual.data.first()[SettingsKeys.OPERA_SERVER_ADDRESS] })
                assertEquals(2, catalog.europeanRequests.get())
                assertEquals(1, catalog.asianRequests.get())
            } finally {
                model.viewModelScope.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    private class RetryingCatalog(private val asian: OperaProxyServer) : OperaProxyServerCatalog {
        val europeanRequests = AtomicInteger()
        val asianRequests = AtomicInteger()
        val retryStarted = CompletableDeferred<Unit>()
        val retryCancelled = CompletableDeferred<Unit>()
        val oldResult = CompletableDeferred<List<OperaProxyServer>>()

        override suspend fun list(region: OperaRegion): List<OperaProxyServer> = when (region) {
            OperaRegion.EU -> {
                if (europeanRequests.incrementAndGet() == 1) throw IOException("catalog unavailable")
                retryStarted.complete(Unit)
                try {
                    oldResult.await()
                } catch (cancelled: CancellationException) {
                    retryCancelled.complete(Unit)
                    throw cancelled
                }
            }
            OperaRegion.AS -> {
                asianRequests.incrementAndGet()
                listOf(asian)
            }
            OperaRegion.AM -> error("unexpected region")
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
