package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DESKTOP_SPLIT_TUNNEL_SCROLL_TAG
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalTestApi::class)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopDnsWriteFeedbackOwnershipTest {
    @TempDir lateinit var home: Path
    private var originalHome: String? = null
    private val error = "Не удалось сохранить DNS-сервер."

    @BeforeEach
    fun isolateHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    fun refusedDnsWriteRemainsOnItsOwnScreenThroughBackAndLanguageSave() = withDns { fixture ->
        val initial = fixture.initial
        RefusedPreferencesWrite().use { refused ->
            refuseGoogle(fixture, refused)
        }
        assertEquals(initial, fixture.store.load())

        back("ru")
        openDns(fixture.state, "ru")
        showError()
        back("ru")
        back("ru")
        onNodeWithText(error).assertDoesNotExist()
        scrollSettingsPageToTarget(fixture.state.settingsScrollState, DesktopSettingsNavTestTags.LANGUAGE)
        onNodeWithTag(DesktopSettingsNavTestTags.LANGUAGE).performClick()
        onNodeWithText(error).assertDoesNotExist()
        onNodeWithTag(LanguageScreenTestTags.rowTag("en")).performClick()
        val afterLanguage = initial.copy(languageTag = "en")
        assertEquals(afterLanguage, fixture.store.load())

        back("en")
        openSplitTunnel(fixture.state, "en")
        openDns(fixture.state, "en")
        onNodeWithText("Could not save the DNS server.").performScrollTo().assertIsDisplayed()
        onNodeWithText(error).assertDoesNotExist()
        pickGoogle()
        assertEquals(afterLanguage.copy(dnsPresetId = "google"), fixture.store.load())
        onNodeWithText(error).assertDoesNotExist()
    }

    @Test
    fun onlySuccessfulCoreReplacementClearsEarlierDnsFeedback() = withDns { fixture ->
        val initial = fixture.initial
        val replacement = initial.copy(dnsPresetId = "google")
        val archive = DesktopBackupData(
            preferences = replacement, warpProfiles = emptyList(),
            categories = setOf(BackupCategory.CORE, BackupCategory.MASQUE),
        )
        val core = setOf(BackupCategory.CORE)
        RefusedPreferencesWrite().use { refused ->
            refuseGoogle(fixture, refused)
            assertFailsWith<DesktopBackupStoreWriteException> {
                fixture.state.restoreDesktopBackup(archive, core, onboardingImport = true)
            }
            refused.assertUnchanged(initial)
            assertEquals(initial, fixture.state.userPreferences)
            showError()
        }

        val partial = fixture.state.restoreDesktopBackup(archive, setOf(BackupCategory.MASQUE), onboardingImport = true)
        runOnIdle { fixture.state.applyDesktopRestore(partial) }
        assertEquals(initial, fixture.store.load())
        showError()

        val committed = fixture.state.restoreDesktopBackup(archive, core, onboardingImport = true)
        assertEquals(replacement, fixture.store.load())
        assertEquals(initial, fixture.state.userPreferences)
        showError()
        runOnIdle { fixture.state.applyDesktopRestore(committed) }
        assertEquals(replacement, fixture.state.userPreferences)
        onNodeWithText("Google · 8.8.8.8").assertIsDisplayed()
        onNodeWithText(error).assertDoesNotExist()
    }

    private fun ComposeUiTest.refuseGoogle(fixture: DnsFixture, refused: RefusedPreferencesWrite) {
        pickGoogle()
        showError()
        onNodeWithText("Google · 8.8.8.8").assertDoesNotExist()
        refused.assertUnchanged(fixture.initial)
        assertEquals(fixture.initial, fixture.state.userPreferences)
    }

    private fun ComposeUiTest.pickGoogle() {
        onNodeWithText("DNS-сервер").performScrollTo().performClick()
        onNodeWithTag("desktop-dns-preset-quad9").assertIsSelected()
        onNodeWithTag("desktop-dns-preset-google").performClick()
    }

    private fun ComposeUiTest.showError() {
        onNodeWithText(error).performScrollTo().assertIsDisplayed()
    }

    private fun ComposeUiTest.back(language: String) {
        onNodeWithContentDescription(DesktopStrings.get("settings_back", language)).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.openSplitTunnel(state: DesktopAppState, language: String) {
        val split = onNodeWithText(DesktopStrings.get("settings_allowed_apps_title", language))
        scrollToTarget(state.settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, split)
        split.performClick()
    }

    private fun ComposeUiTest.openDns(state: DesktopAppState, language: String) {
        val dns = onNodeWithText(DesktopStrings.get("desktop_dns_tun", language))
        scrollToTarget(state.splitTunnelScrollState, DESKTOP_SPLIT_TUNNEL_SCROLL_TAG, dns)
        dns.performClick()
        waitForIdle()
        assertEquals(SettingsDestination.Dns, state.settingsDestination)
    }

    private fun withDns(block: ComposeUiTest.(DnsFixture) -> Unit) {
        val initial = DesktopUserPreferences(manualEngineId = "FPTN", dnsPresetId = "quad9", languageTag = "ru")
        val store = DesktopPreferencesStore()
        store.save(initial)
        DesktopAppTestFixture(home).use { desktop ->
            val state = desktop.contentState()
            state.navigationState.openSettingsTab(DesktopTab.SplitTunnel)
            state.navigationState.openDestinationFromCurrentTab(SettingsDestination.Dns)
            runComposeUiTest {
                setContent { DnsRoutes(state) }
                block(DnsFixture(state, store, initial))
            }
        }
    }

    private data class DnsFixture(
        val state: DesktopAppState,
        val store: DesktopPreferencesStore,
        val initial: DesktopUserPreferences,
    )

    private class RefusedPreferencesWrite : AutoCloseable {
        private val settings = DesktopPaths.current.preferences()
        private val parked = settings.resolveSibling("${settings.fileName}.saved")
        private val bytes = Files.readAllBytes(settings)

        init {
            Files.move(settings, parked)
            try {
                Files.createDirectory(settings)
                Files.writeString(settings.resolve("blocker"), "prevent replacement")
            } catch (failure: Exception) {
                close()
                throw failure
            }
        }

        fun assertUnchanged(expected: DesktopUserPreferences) {
            assertContentEquals(bytes, Files.readAllBytes(parked))
            assertEquals(expected, DesktopPreferencesStore(parked).load())
        }

        override fun close() {
            if (Files.exists(parked)) {
                Files.deleteIfExists(settings.resolve("blocker"))
                Files.deleteIfExists(settings)
                Files.move(parked, settings)
            }
        }
    }
}

@Composable
private fun DnsRoutes(state: DesktopAppState) {
    OzeroDesktopTheme(languageTag = state.userPreferences.languageTag ?: "ru") {
        Column(Modifier.size(480.dp, 1000.dp)) {
            when (state.selectedTab) {
                DesktopTab.SplitTunnel -> {
                    DesktopHeader(
                        desktopScreenTitle(state.selectedTab, null),
                        onBack = state.navigationState::back,
                    )
                    state.AppSplitTunnel(Modifier.weight(1f))
                }
                DesktopTab.Settings -> {
                    if (state.settingsDestination == SettingsDestination.Dns) {
                        DesktopHeader(
                            desktopScreenTitle(state.selectedTab, state.settingsDestination),
                            onBack = state.navigationState::back,
                        )
                    }
                    state.AppSettings(Modifier.weight(1f))
                }
                else -> error("Unexpected navigation target")
            }
        }
    }
}
