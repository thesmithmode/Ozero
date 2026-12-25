package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
internal class DesktopProfileLocaleParityTest : WarpProfileSettingsScreenTestFixture() {
    @ParameterizedTest
    @CsvSource(
        "ru|Профили|Создать копию",
        "en|Profiles|Create a copy",
        "zh-CN|配置文件|创建副本",
        "es|Perfiles|Crear una copia",
        "ar|ملفات التعريف|إنشاء نسخة",
        "fr|Profils|Créer une copie",
        "hi|प्रोफ़ाइल|कॉपी बनाएँ",
        "pt|Perfis|Criar uma cópia",
        "de|Profile|Kopie erstellen",
        "ja|プロファイル|コピーを作成",
        delimiter = '|',
    )
    fun `WARP ordinary profile controls use the same localized labels as Android`(
        language: String,
        heading: String,
        copyLabel: String,
    ) = runComposeUiTest {
        val calls = Calls()
        val initial = State(emptyList(), null, stopped)
        val update = render(initial, calls, languageTag = language)
        onNodeWithText(DesktopStrings.get("warp_generate", language)).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("warp_import_file", language)).assertIsDisplayed()

        update(initial.copy(registering = true))
        onNodeWithText(DesktopStrings.get("warp_registering", language)).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("warp_cancel_generation", language)).assertIsDisplayed()

        val profile = slot("sample", "Example", ipv6 = false)
        update(initial.copy(profiles = listOf(profile), selected = profile.id))
        onNodeWithText(heading).performScrollTo().assertIsDisplayed()
        onNodeWithText(copyLabel).performScrollTo().assertIsDisplayed()
        click(DesktopStrings.get("desktop_route_edit", language))
        onNodeWithText(DesktopStrings.get("warp_edit_title", language)).assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("warp_edit_save", language)).assertIsDisplayed()
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("warp_field_name", language)).assertExists()
        assertTrue(calls.events.isEmpty())
        assertTrue(calls.edits.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "ru|URnetwork как резерв для WARP|Добавить URnetwork после WARP|Цепочка ByeDPI → Sing-box",
        "en|URnetwork as a fallback for WARP|Add URnetwork after WARP|ByeDPI → Sing-box chain",
        "zh-CN|将 URnetwork 用作 WARP 的备用选项|在 WARP 之后添加 URnetwork|ByeDPI → Sing-box 链",
        "es|URnetwork como alternativa a WARP|Añadir URnetwork después de WARP|Cadena ByeDPI → Sing-box",
        "ar|URnetwork كخيار احتياطي لـ WARP|إضافة URnetwork بعد WARP|سلسلة ByeDPI → Sing-box",
        "fr|URnetwork en secours de WARP|Ajouter URnetwork après WARP|Chaîne ByeDPI → Sing-box",
        "hi|WARP के लिए URnetwork बैकअप विकल्प|WARP के बाद URnetwork जोड़ें|ByeDPI → Sing-box चेन",
        "pt|URnetwork como alternativa ao WARP|Adicionar URnetwork após WARP|Cadeia ByeDPI → Sing-box",
        "de|URnetwork als Ausweichoption für WARP|URnetwork nach WARP hinzufügen|ByeDPI → Sing-box-Kette",
        "ja|WARP の代替としての URnetwork|WARP の後に URnetwork を追加|ByeDPI → Sing-box チェーン",
        delimiter = '|',
    )
    fun `Auto extra guidance uses the selected interface language without invoking actions`(
        language: String,
        heading: String,
        addLabel: String,
        chainHeading: String,
    ) = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                Box(Modifier.size(900.dp, 1000.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("WARP", "FPTN"),
                        manualEngineId = null,
                        onMove = { _, _ -> error("Unexpected priority change") },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = { error("Unexpected chain change") },
                        onEnableUrNetworkAuto = { error("Unexpected selection") },
                    )
                }
            }
        }
        onNodeWithText(heading).performScrollTo().assertIsDisplayed()
        onNodeWithText(addLabel).assertIsDisplayed()
        onNodeWithText(chainHeading).performScrollTo().assertIsDisplayed()
    }
}
