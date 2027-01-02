package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.EngineSettingsComparisonFixture
import ru.ozero.app.ui.UrnetworkBalanceComparisonFixture
import ru.ozero.app.ui.settings.engines.GfVpnAdvancedButton
import ru.ozero.desktop.DesktopHeader
import ru.ozero.desktop.DesktopPalette
import ru.ozero.desktop.DesktopTab
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.SettingsDestination
import ru.ozero.desktop.desktopScreenTitle
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.enginefptn.FptnBypassMethod

@OptIn(ExperimentalTestApi::class)
class EngineSettingsSharedScreenshotTest {
    @Test
    fun sharedEngineSettingsAt360Dp() = runComposeUiTest {
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        setContent { OzeroDesktopTheme { EngineSettingsComparisonFixture(gf, ur, fixed, direct, region) } }
        val viewport = onNodeWithTag("engine_settings_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "engine-settings-shared-360.png")

        onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        onNodeWithTag("ur-region").performClick().assertIsSelected()
    }

    @Test
    fun productionGfVpnAt360Dp() = runComposeUiTest {
        val links = (1..13).joinToString("\n") { "trojan://pw@ru$it.example:443#🇷🇺 RU$it" } +
            "\ntrojan://pw@de.example:443#🇩🇪 Berlin"
        val catalog = GfVpnShareLinks.parseAll(links)
        val loaded = mutableStateOf(false)
        val runtimeAvailable = mutableStateOf(true)
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    Surface(
                        Modifier.size(360.dp, 640.dp).testTag("gfvpn-production-360"),
                        color = OzeroDesktopPalette.Bg0,
                    ) {
                        Column {
                            DesktopHeader(
                                title = desktopScreenTitle(DesktopTab.Settings, SettingsDestination.GfVpn),
                                actions = { GfVpnAdvancedButton(desktopString("gfvpn_advanced_title")) {} },
                                onBack = {},
                            )
                            DesktopGfVpnSettingsScreen(
                                settings = GfVpnV2Settings(manualLinks = if (loaded.value) links else ""),
                                nodes = if (loaded.value) catalog else emptyList(),
                                runtimeSupported = runtimeAvailable.value,
                                latencies = emptyMap(),
                                autoEnabled = false,
                                state = DesktopVpnController.State.STOPPED,
                                actions = DesktopGfVpnActions(),
                                modifier = Modifier.weight(1f),
                                showTitle = false,
                                advanced = false,
                            )
                        }
                    }
                }
            }
        }
        val viewport = onNodeWithTag("gfvpn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        val backgroundPixel = IntArray(1)
        viewport.captureToImage().readPixels(backgroundPixel, startX = 0, startY = 100, width = 1, height = 1)
        assertEquals(DesktopPalette.Dark.Bg0.toArgb(), backgroundPixel.single())
        onNodeWithContentDescription("Дополнительные настройки gfVPN").assertIsDisplayed()
        onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        onNodeWithText("Ядро встроено. Выберите gfVPN на главном экране.").assertIsDisplayed()
        onNodeWithText("Добавьте ссылку на сервер или подписку.").assertIsDisplayed()
        runOnIdle { loaded.value = true }
        onNodeWithText("🇷🇺 Россия — серверов: 13").assertIsDisplayed()
        runOnIdle { runtimeAvailable.value = false }
        onNodeWithText("На этом устройстве ядро gfVPN недоступно.").assertIsDisplayed()
        onNodeWithText("🇷🇺 Россия — серверов: 13").assertIsDisplayed()
        val firstCountry = onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:RU")
        assertTrue(firstCountry.getUnclippedBoundsInRoot().bottom <= viewport.getUnclippedBoundsInRoot().bottom)
        saveComparisonScreenshot(viewport, "gfvpn-production-360.png")
        val sources = gfVpnNodeTag("gfvpn-go-to-sources").assertIsDisplayed()
        assertTrue(firstCountry.getUnclippedBoundsInRoot().bottom < sources.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun productionFptnAt360Dp() = runComposeUiTest {
        var backs = 0
        val bypass = mutableStateOf(FptnBypassMethod.SNI)
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    Column(Modifier.size(360.dp, 640.dp).testTag("fptn-production-360")) {
                        FptnDesktopSettingsScreen(
                            onBack = { backs++ },
                            modifier = Modifier.weight(1f),
                            servers = emptyList(),
                            selectedServer = null,
                            sniEditorState = FptnSniEditorUiState(
                                DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null,
                            ),
                            sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                            state = DesktopVpnController.State.STOPPED,
                            operationPending = false,
                            failure = null,
                            onSelectServer = {},
                            advanced = FptnAdvancedSettings(
                                bypassMethod = bypass.value,
                                onBypassMethodChange = { bypass.value = it },
                            ),
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("fptn-production-360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        assertEquals(640.dp, viewport.getUnclippedBoundsInRoot().bottom - viewport.getUnclippedBoundsInRoot().top)
        onNodeWithTag("fptn_token_card").assertIsDisplayed()
        onNodeWithTag("fptn_about_card").assertDoesNotExist()
        onNodeWithText("Импортировать токен").assertDoesNotExist()
        saveComparisonScreenshot(viewport, "fptn-production-360.png")
        onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        onNodeWithTag("fptn_bypass_reality").performScrollTo().performClick()
        onNodeWithTag("fptn_bypass_reality_sni_reality_chrome_149").performScrollTo().performClick()
        runOnIdle { assertEquals(FptnBypassMethod.SNI_REALITY_CHROME_149, bypass.value) }
        onNodeWithTag("fptn_sni_field").performScrollTo().assertIsDisplayed()
        onNodeWithTag("fptn_sni_reset").assertIsEnabled()
        onNodeWithTag("fptn_sni_save").assertIsEnabled()
        onNodeWithTag("fptn_close").performScrollTo().performClick()
        onNodeWithTag("fptn_back").performClick()
        runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun productionFptnExperimentalSaveAndCancel() = runComposeUiTest {
        val preferences = mutableStateOf(DesktopUserPreferences())
        var saves = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                FptnDesktopSettingsScreen(
                    servers = emptyList(), selectedServer = null,
                    sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                    sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                    state = DesktopVpnController.State.STOPPED, operationPending = false, failure = null,
                    onSelectServer = {},
                    advanced = FptnAdvancedSettings(
                        preferences = preferences.value,
                        onExperimentalSave = { network, ip, attempts, pause, reset ->
                            saves++
                            preferences.value = preferences.value.copy(
                                fptnReconnectOnNetworkChange = network, fptnReconnectOnIpChange = ip,
                                fptnMaxReconnectAttempts = attempts, fptnReconnectPauseSeconds = pause,
                                fptnResetServerOnDisconnect = reset,
                            )
                        },
                    ),
                )
            }
        }
        onNodeWithTag("fptn_experimental_button").performScrollTo().performClick()
        onNodeWithTag("fptn_exp_max_attempts").performSemanticsAction(SemanticsActions.SetProgress) { it(10f) }
        onNodeWithTag("fptn_exp_cancel").performClick()
        runOnIdle {
            assertEquals(0, saves)
            assertEquals(5, preferences.value.fptnMaxReconnectAttempts)
        }
        onNodeWithTag("fptn_experimental_button").performScrollTo().performClick()
        onNodeWithText("Число попыток: 5").assertExists()
        onNodeWithTag("fptn_exp_max_attempts").performSemanticsAction(SemanticsActions.SetProgress) { it(7f) }
        onNodeWithTag("fptn_exp_pause_seconds").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        onNodeWithTag("fptn_exp_save").performClick()
        runOnIdle {
            assertEquals(1, saves)
            assertEquals(7, preferences.value.fptnMaxReconnectAttempts)
            assertEquals(4, preferences.value.fptnReconnectPauseSeconds)
        }
    }

    @Test
    fun sharedUrnetworkBalanceAt360Dp() = runComposeUiTest {
        setContent { OzeroDesktopTheme { UrnetworkBalanceComparisonFixture() } }
        val viewport = onNodeWithTag("urnetwork_balance_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "urnetwork-balance-shared-360.png")
    }
}
