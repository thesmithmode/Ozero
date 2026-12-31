package ru.ozero.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.intl.LocaleList

internal data class SettingsLocale(
    val tag: String?,
    val language: String,
    val back: String,
    val settings: String,
    val selection: String,
)

internal val settingsLocales = listOf(
    SettingsLocale("ru", "Язык", "Назад", "Настройки", "Русский"),
    SettingsLocale("en", "Language", "Back", "Settings", "English"),
    SettingsLocale("zh-CN", "语言", "返回", "设置", "中文 (简体)"),
    SettingsLocale("es", "Idioma", "Atrás", "Ajustes", "Español"),
    SettingsLocale("ar", "اللغة", "رجوع", "الإعدادات", "العربية"),
    SettingsLocale("fr", "Langue", "Retour", "Réglages", "Français"),
    SettingsLocale("hi", "भाषा", "वापस", "सेटिंग्स", "हिन्दी"),
    SettingsLocale("pt", "Idioma", "Voltar", "Ajustes", "Português"),
    SettingsLocale("de", "Sprache", "Zurück", "Einstellungen", "Deutsch"),
    SettingsLocale("ja", "言語", "戻る", "設定", "日本語"),
    SettingsLocale(null, "Language", "Back", "Settings", "System"),
)

@Composable
@OptIn(ExperimentalTestApi::class)
internal fun WithSettingsLocale(tag: String, content: @Composable () -> Unit) {
    DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(tag))) { content() }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.activateNextWithEnter(from: SemanticsNodeInteraction, next: SemanticsNodeInteraction) {
    // A dialog has its own window, so leave touch mode on the source node's Compose view.
    val view = (from.fetchSemanticsNode().root as ViewRootForTest).view
    runOnIdle {
        if (view.isInTouchMode) view.requestFocusFromTouch()
        check(!view.isInTouchMode)
    }
    from.performSemanticsAction(SemanticsActions.RequestFocus)
    from.assertIsFocused().performKeyInput { pressKey(Key.Tab) }
    next.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
}
