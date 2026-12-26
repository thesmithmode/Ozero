package ru.ozero.app.ui.settings

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w540dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsPersistenceComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var gate: CompletableDeferred<Unit>? = null
    private val writes = mutableListOf<Preferences>()
    private val bootChanges = mutableListOf<Pair<Boolean, Boolean?>>()
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            gate?.await()
            data.value = next
            writes += next
            return next
        }
    }
    private val repository = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) {
                bootChanges += enabled to store.data.value[SettingsKeys.AUTO_START]
            }
        },
    )
    private lateinit var model: SettingsViewModel
    private var exits = 0

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun render(initial: Preferences, context: Context = rule.activity): StateRestorationTester {
        store.data.value = initial
        model = rule.runOnUiThread { SettingsViewModel(repository) }
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                OzeroTheme {
                    SettingsScreen(
                        onBack = { exits++ },
                        onOpenAllowedApps = {},
                        onOpenServers = {},
                        viewModel = model,
                    )
                }
            }
        }
        rule.waitForIdle()
        return restoration
    }

    private fun tag(id: String) = rule.onNodeWithTag(id)

    private fun row(id: String) = tag(id).also {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(id))
        it.performScrollTo().assertIsDisplayed()
    }

    private fun toggle(id: String) = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(id))).also {
        row(id)
        it.performScrollTo()
    }

    @Test
    fun unavailableChoicesDoNotReplaceTheStoredSettingWhenOptionsChange() {
        val choices = mutableStateOf(emptyList<Pair<String, String>>())
        val enabled = mutableStateOf(true)
        val selected = mutableStateOf("stored")
        val changes = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                SettingsDropdown("Mode", selected.value, choices.value, enabled.value) { changes += it }
            }
        }
        rule.onNodeWithText("Выбор недоступен").assertIsNotEnabled()
        rule.runOnIdle { choices.value = listOf("other" to "Other") }
        rule.onNodeWithText("Выбор недоступен").assertIsEnabled()
        rule.runOnIdle {
            enabled.value = false
            choices.value = choices.value + ("stored" to "Saved")
        }
        rule.onNodeWithText("Saved").assertIsNotEnabled()
        rule.runOnIdle { assertTrue(changes.isEmpty()) }
    }

    @Test
    fun autoStartGatewayRunsOnlyAfterCommitAndCancelledChangeCanBeRetried() {
        val restoration = render(emptyPreferences())
        val auto = toggle(SettingsTestTags.AUTO_START_SWITCH)
        val rejected = CompletableDeferred<Unit>()
        gate = rejected
        auto.assertIsOff().performClick()
        auto.assertIsOff()
        assertTrue(bootChanges.isEmpty())
        rule.runOnIdle { rejected.cancel() }
        auto.assertIsOff()
        assertTrue(writes.isEmpty())
        assertNull(store.data.value[SettingsKeys.AUTO_START])

        val accepted = CompletableDeferred<Unit>()
        gate = accepted
        auto.performClick()
        restoration.emulateSavedInstanceStateRestore()
        toggle(SettingsTestTags.AUTO_START_SWITCH).assertIsOff()
        assertTrue(bootChanges.isEmpty())
        rule.runOnIdle { accepted.complete(Unit) }
        toggle(SettingsTestTags.AUTO_START_SWITCH).assertIsOn()
        assertEquals(listOf(true to true), bootChanges)
        gate = null
        toggle(SettingsTestTags.AUTO_START_SWITCH).performClick()
        auto.assertIsOff()
        assertEquals(listOf(true to true, false to false), bootChanges)
        assertEquals(2, writes.size)
    }

    @Test
    fun unknownStoredModesFallBackWithoutWritingAndEachSelectionRepairsOnlyItsOwnKey() {
        val initial = preferencesOf(
            SettingsKeys.MANUAL_ENGINE to "retired",
            SettingsKeys.TRAFFIC_MODE to "removed",
            SettingsKeys.APP_MODE to "legacy",
            SettingsKeys.UI_LOCALE_TAG to "unknown",
        )
        val restoration = render(initial)
        rule.onNodeWithTag(SettingsTestTags.APP_MODE_SIMPLE).assertDoesNotExist()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).assertIsSelected()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        row(SettingsTestTags.LANGUAGE_ROW)
            .assertTextContains(rule.activity.getString(R.string.settings_language_system))
        assertTrue(writes.isEmpty())
        assertEquals(initial, store.data.value)

        row(SettingsTestTags.TRAFFIC_MODE_PROXY).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsSelected()
        assertEquals("retired", store.data.value[SettingsKeys.MANUAL_ENGINE])
        assertEquals("legacy", store.data.value[SettingsKeys.APP_MODE])
        row(SettingsTestTags.AUTO_MODE_OPEN_ROW).assertIsDisplayed()
        tag(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.MASQUE.name).assertDoesNotExist()
        tag(SettingsTestTags.MANUAL_ENGINE_PREFIX + "TGWSS").assertDoesNotExist()
        for (engine in listOf(
            EngineId.GFVPN, EngineId.SINGBOX,
            EngineId.OPERA, EngineId.WARP,
        )) {
            val id = SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name
            row(id).performClick()
            row(id).assertIsSelected()
            row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsNotSelected()
            assertEquals(engine.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
            assertEquals(TrafficMode.PROXY.name, store.data.value[SettingsKeys.TRAFFIC_MODE])
        }
        rule.runOnIdle {
            runBlocking {
                repository.setWarpTransport(EngineId.MASQUE)
                repository.setManualEngine(EngineId.MASQUE)
            }
        }
        val warpRow = row(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name)
        warpRow.assertIsSelected().performClick()
        assertEquals(EngineId.MASQUE.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
        assertEquals(EngineId.MASQUE.name, store.data.value[SettingsKeys.WARP_TRANSPORT])
        restoration.emulateSavedInstanceStateRestore()
        row(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name).assertIsSelected()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        assertEquals(
            preferencesOf(
                SettingsKeys.APP_MODE to "legacy",
                SettingsKeys.TRAFFIC_MODE to TrafficMode.PROXY.name,
                SettingsKeys.UI_LOCALE_TAG to "unknown",
                SettingsKeys.WARP_TRANSPORT to EngineId.MASQUE.name,
            ),
            store.data.value,
        )
        assertTrue(bootChanges.isEmpty())
    }

    @Test
    fun unavailableVpnSettingsCanBeRetriedWithoutDismissingTheBannerOrChangingProtection() {
        val attempts = mutableListOf<Intent>()
        val context = object : ContextWrapper(rule.activity) {
            override fun startActivity(intent: Intent) {
                attempts += intent
                when (attempts.size) {
                    1 -> throw ActivityNotFoundException()
                    2 -> throw SecurityException()
                }
            }
        }
        val initial = preferencesOf(SettingsKeys.KILLSWITCH_ENABLED to true)
        render(initial, context)
        val title = rule.onNodeWithText(rule.activity.getString(R.string.settings_always_on_banner_title))
        val configure = rule.onNodeWithText(rule.activity.getString(R.string.settings_always_on_banner_configure))
        toggle(SettingsTestTags.KILLSWITCH_SWITCH).assertIsOn()
        repeat(3) {
            configure.performScrollTo().performClick()
            title.assertExists()
            configure.assertIsEnabled()
            assertEquals(initial, store.data.value)
            assertTrue(writes.isEmpty())
        }
        assertEquals(List(3) { "android.net.vpn.SETTINGS" }, attempts.map { it.action })
        attempts.forEach { assertTrue(it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0) }
        toggle(SettingsTestTags.KILLSWITCH_SWITCH).performClick()
        title.assertDoesNotExist()
        configure.assertDoesNotExist()
        toggle(SettingsTestTags.KILLSWITCH_SWITCH).performClick()
        title.assertExists()
        assertEquals(initial, store.data.value)
        assertEquals(3, attempts.size)
    }

    @Test
    fun automaticPriorityReordersCurrentRowsWhileManualSelectionAndOperaAvailabilityChange() {
        val raw = "WARP,unknown,TGWSS,WARP,OPERA,GFVPN"
        store.data.value = preferencesOf(
            SettingsKeys.MANUAL_ENGINE to EngineId.FPTN.name,
            SettingsKeys.ENGINE_AUTO_PRIORITY to raw,
        )
        model = rule.runOnUiThread { SettingsViewModel(repository) }
        val restoration = StateRestorationTester(rule)
        restoration.setContent { OzeroTheme { AutoModeSettingsScreen(onBack = { exits++ }, viewModel = model) } }
        fun up(engine: EngineId) = tag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + engine.name)
        fun down(engine: EngineId) = tag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + engine.name)
        fun position(index: Int, engine: EngineId) =
            rule.onNodeWithText("$index. ${engine.displayName}").assertExists()

        val warning = tag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING)
        warning.assertExists()
        tag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + "TGWSS").assertDoesNotExist()
        down(EngineId.OPERA).assertDoesNotExist()
        up(EngineId.WARP).assertIsNotEnabled()
        position(1, EngineId.WARP)
        position(2, EngineId.GFVPN)
        assertEquals(raw, store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY])
        up(EngineId.GFVPN).performClick()
        position(1, EngineId.GFVPN)
        position(2, EngineId.WARP)
        up(EngineId.GFVPN).assertIsNotEnabled()
        up(EngineId.WARP).assertIsEnabled()
        val afterGfVpnMove = listOf(
            EngineId.GFVPN, EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK,
            EngineId.SINGBOX, EngineId.FPTN, EngineId.MASQUE,
        )
        assertEquals(afterGfVpnMove.joinToString(",") { it.name }, store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(EngineId.FPTN.name, store.data.value[SettingsKeys.MANUAL_ENGINE])
        rule.runOnIdle {
            runBlocking {
                repository.setManualEngine(null)
                repository.setOperaAutoEnabled(true)
            }
        }
        warning.assertDoesNotExist()
        down(EngineId.OPERA).assertIsNotEnabled()
        up(EngineId.OPERA).performScrollTo().performClick()
        position(6, EngineId.OPERA)
        tag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + EngineId.MASQUE.name).assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        position(6, EngineId.OPERA)
        rule.runOnIdle { runBlocking { repository.setOperaAutoEnabled(false) } }
        up(EngineId.OPERA).assertDoesNotExist()
        tag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + EngineId.MASQUE.name).assertDoesNotExist()
        assertEquals(
            afterGfVpnMove.joinToString(",") { it.name },
            store.data.value[SettingsKeys.ENGINE_AUTO_PRIORITY],
        )
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, exits)
    }

    @Test
    fun unavailableSavedLanguageRemainsUnselectedUntilTheSystemChoiceCommits() {
        store.data.value = preferencesOf(SettingsKeys.UI_LOCALE_TAG to SettingsModel.LOCALE_ID)
        model = rule.runOnUiThread { SettingsViewModel(repository) }
        mockkObject(LocaleApplier)
        try {
            every { LocaleApplier.apply(null) } returns Unit
            every { LocaleApplier.apply(SettingsModel.LOCALE_JA) } returns Unit
            rule.setContent { OzeroTheme { LanguageScreen(onBack = { exits++ }, viewModel = model) } }
            val system = tag(LanguageScreenTestTags.rowTag(null))
            val japanese = tag(LanguageScreenTestTags.rowTag(SettingsModel.LOCALE_JA))
            tag(LanguageScreenTestTags.rowTag(SettingsModel.LOCALE_ID)).assertDoesNotExist()
            system.assertIsNotSelected()
            japanese.assertIsNotSelected()
            assertTrue(writes.isEmpty())

            val commit = CompletableDeferred<Unit>()
            gate = commit
            system.performClick()
            system.assertIsNotSelected()
            verify(exactly = 0) { LocaleApplier.apply(null) }
            rule.runOnIdle { commit.complete(Unit) }
            system.assertIsSelected()
            assertNull(store.data.value[SettingsKeys.UI_LOCALE_TAG])
            verify(exactly = 1) { LocaleApplier.apply(null) }
            gate = null
            japanese.performScrollTo().performClick()
            japanese.assertIsSelected()
            system.assertIsNotSelected()
            assertEquals(SettingsModel.LOCALE_JA, store.data.value[SettingsKeys.UI_LOCALE_TAG])
            verify(exactly = 1) { LocaleApplier.apply(SettingsModel.LOCALE_JA) }
            rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
            assertEquals(1, exits)
            assertEquals(2, writes.size)
        } finally {
            unmockkObject(LocaleApplier)
        }
    }
}
