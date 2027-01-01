package ru.ozero.app.ui.splittunnel

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelController
import ru.ozero.corestorage.OzeroDatabase
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SplitTunnelMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelInactiveListActionsTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun allAppsModeDoesNotOfferToClearAnotherModesSavedSelection() {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = db.appSplitRuleDao()
        val allowed = AppSplitRule("org.example.allowed")
        val blocked = AppSplitRule("org.example.blocked", isExcluded = true)
        val prefs = SplitTunnelTestSettings()
        runBlocking {
            dao.replaceAll(listOf(allowed, blocked))
            prefs.setSplitMode(SplitTunnelMode.ALLOWLIST)
        }
        val apps = listOf(allowed, blocked).map { InstalledApp(it.packageName, it.packageName, isSystem = false) }
        val model = SplitTunnelViewModel(SplitTunnelTestApps(apps), dao, prefs, TunnelController())
        try {
            rule.setContent { OzeroTheme { SplitTunnelScreen(onBack = {}, viewModel = model) } }
            awaitMode(model, SplitTunnelMode.ALLOWLIST, 1)
            selected(allowed.packageName).assertIsOn()
            openMode(SplitTunnelMode.ALL)
            awaitMode(model, SplitTunnelMode.ALL)
            rule.onNodeWithTag(SplitTunnelTestTags.MODE_DESCRIPTION).assertExists()
            rule.onNodeWithTag(SplitTunnelTestTags.APPS_LIST).assertDoesNotExist()
            rule.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertDoesNotExist()
            rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertDoesNotExist()
            openMode(SplitTunnelMode.BLOCKLIST)
            awaitMode(model, SplitTunnelMode.BLOCKLIST, 1)
            selected(blocked.packageName).assertIsOn()
            rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
            awaitMode(model, SplitTunnelMode.BLOCKLIST, 0)
            openMode(SplitTunnelMode.ALLOWLIST)
            awaitMode(model, SplitTunnelMode.ALLOWLIST, 1)
            selected(allowed.packageName).assertIsOn()
            assertEquals(listOf(allowed), runBlocking { dao.getForMode(false) })
            assertEquals(emptyList<AppSplitRule>(), runBlocking { dao.getForMode(true) })
        } finally {
            model.viewModelScope.cancel()
            db.close()
        }
    }

    private fun awaitMode(model: SplitTunnelViewModel, mode: SplitTunnelMode, count: Int? = null) {
        rule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = model.uiState.value as? SplitTunnelUiState.Content
            state?.mode == mode && (count == null || state.selectedCount == count)
        }
        rule.waitForIdle()
    }

    private fun openMode(mode: SplitTunnelMode) {
        rule.onNodeWithTag(SplitTunnelTestTags.MODE_SEGMENT_PREFIX + mode.name).performClick()
    }

    private fun selected(pkg: String) = rule.onNode(
        isToggleable() and hasAnyAncestor(hasTestTag(SplitTunnelTestTags.APP_ROW_PREFIX + pkg)),
    )
}
