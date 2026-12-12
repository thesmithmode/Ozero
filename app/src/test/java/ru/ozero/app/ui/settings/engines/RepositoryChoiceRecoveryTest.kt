package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RepositoryChoiceRecoveryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var writeGate: CompletableDeferred<Unit>? = null
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val result = transform(data.value)
            writeGate?.await()
            data.value = result
            return result
        }
    }
    private val repository = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = error("Unexpected boot receiver update")
        },
    )
    private val models = mutableListOf<ViewModel>()
    private val first = OperaProxyServer("DE", "Germany", "eu.example", "192.0.2.1", 443, 12)

    @After
    fun release() {
        models.forEach { it.viewModelScope.cancel() }
    }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun showOpera(catalog: OperaProxyServerCatalog) {
        val model = rule.runOnIdle { OperaEngineSettingsViewModel(repository, catalog).also(models::add) }
        rule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = model) } }
    }

    @Test
    fun tappingActiveRegionKeepsTheLoadedServersAndManualSelection() {
        val requested = mutableListOf<OperaRegion>()
        showOpera { region ->
            requested += region
            listOf(first)
        }
        rule.onNodeWithText(first.host).performClick()
        text(R.string.opera_region_europe).assertIsSelected().performClick()
        text(R.string.opera_checking_servers).assertDoesNotExist()
        rule.onNodeWithText(first.host).assertExists()
        assertEquals(first.selection, store.data.value[SettingsKeys.OPERA_SERVER_ADDRESS])
        assertEquals(listOf(OperaRegion.EU), requested)
    }

    @Test
    fun returnToCurrentRegionWhilePreviousWriteIsPendingHonorsLastTap() {
        showOpera { region -> if (region == OperaRegion.EU) listOf(first) else emptyList() }
        val gate = CompletableDeferred<Unit>()
        writeGate = gate
        text(R.string.opera_region_asia).performClick()
        text(R.string.opera_region_europe).assertIsSelected().performClick()
        rule.onNodeWithText(first.host).assertExists()
        rule.runOnIdle { gate.complete(Unit) }
        text(R.string.opera_region_europe).assertIsSelected()
        text(R.string.opera_checking_servers).assertDoesNotExist()
        rule.onNodeWithText(first.host).assertExists()
        assertEquals("EU", store.data.value[SettingsKeys.OPERA_REGION])
    }

    @Test
    fun failedCatalogRetriesAndChangingRegionClearsManualAddressBeforeNewListArrives() {
        val requested = mutableListOf<OperaRegion>()
        val asia = CompletableDeferred<List<OperaProxyServer>>()
        showOpera { region ->
            requested += region
            when {
                requested.size == 1 -> throw IOException("offline")
                region == OperaRegion.AS -> asia.await()
                else -> listOf(first)
            }
        }
        text(R.string.opera_servers_load_error).assertExists()
        text(R.string.opera_region_europe).performClick()
        text(R.string.opera_servers_load_error).assertExists()
        text(R.string.opera_test_servers).performScrollTo().performClick()
        text(R.string.opera_servers_load_error).assertDoesNotExist()
        rule.onNodeWithText(first.host).performScrollTo().performClick()
        val selected = rule.onNodeWithText(rule.activity.getString(R.string.opera_selected_server, first.address))
        selected.assertExists()
        text(R.string.opera_random).assertDoesNotExist()
        assertEquals(first.selection, store.data.value[SettingsKeys.OPERA_SERVER_ADDRESS])
        text(R.string.opera_region_asia).performScrollTo().performClick()
        text(R.string.opera_checking_servers).assertExists()
        selected.assertDoesNotExist()
        rule.onNodeWithText(first.host).assertDoesNotExist()
        assertNull(store.data.value[SettingsKeys.OPERA_SERVER_ADDRESS])
        rule.runOnIdle { asia.complete(emptyList()) }
        text(R.string.opera_servers_empty).assertExists()
        text(R.string.opera_random).performClick()
        text(R.string.opera_random).assertIsSelected()
        assertEquals("random", store.data.value[SettingsKeys.OPERA_SELECTION])
        assertEquals(listOf(OperaRegion.EU, OperaRegion.EU, OperaRegion.AS), requested)
    }

    @Test
    fun abandonedRegionCannotReplaceFreshResultsWhenItsLookupFinishesLate() {
        val stale = CompletableDeferred<List<OperaProxyServer>>()
        showOpera { region ->
            if (region == OperaRegion.AS) stale.await() else listOf(first)
        }
        rule.onNodeWithText(first.host).assertExists()
        text(R.string.opera_region_asia).performClick()
        text(R.string.opera_checking_servers).assertExists()
        text(R.string.opera_region_europe).performClick()
        rule.onNodeWithText(first.host).assertExists()
        rule.runOnIdle { stale.complete(listOf(first.copy(host = "obsolete.example"))) }
        rule.onNodeWithText("obsolete.example").assertDoesNotExist()
        rule.onNodeWithText(first.host).performClick()
        text(R.string.opera_auto_selection).performClick()
        text(R.string.opera_auto_selection).assertIsSelected()
        assertNull(store.data.value[SettingsKeys.OPERA_SERVER_ADDRESS])
    }

    @Test
    fun dnsPresetCanReplaceAnUnsavedDraftThenReturnToAutomaticAfterRecreation() {
        val model = rule.runOnIdle { ByeDpiEngineSettingsViewModel(repository).also(models::add) }
        val restoration = StateRestorationTester(rule)
        restoration.setContent { OzeroTheme { ByeDpiEngineSettingsScreen(onBack = {}, viewModel = model) } }
        val field = rule.onNodeWithTag("byedpi_dns_field")
        val save = rule.onNodeWithTag("byedpi_save_btn")
        save.assertIsNotEnabled()
        field.performScrollTo().performTextReplacement("192.0.2.1")
        save.assertIsEnabled()
        rule.onNodeWithText("Quad9").performClick()
        field.assertTextContains("9.9.9.9, 149.112.112.112")
        assertNull(store.data.value[SettingsKeys.CUSTOM_DNS_SERVERS])
        save.performScrollTo().performClick()
        save.assertIsNotEnabled()
        assertEquals("9.9.9.9,149.112.112.112", store.data.value[SettingsKeys.CUSTOM_DNS_SERVERS])
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Quad9").assertIsSelected()
        rule.onNodeWithTag("byedpi_dns_preset_auto").performClick()
        save.assertIsEnabled().performScrollTo().performClick()
        save.assertIsNotEnabled()
        assertNull(store.data.value[SettingsKeys.CUSTOM_DNS_SERVERS])
    }
}
