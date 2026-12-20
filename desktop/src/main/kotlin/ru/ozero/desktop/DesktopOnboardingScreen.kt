package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.launch
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopLanguageLabelKey
import ru.ozero.desktop.settings.desktopString

internal fun shouldShowDesktopOnboarding(
    paths: DesktopPaths = DesktopPaths.current,
    legacySetupExists: () -> Boolean = { DesktopPreferencesStore.hasLegacySetupMarker() },
): Boolean = runCatching {
    val preferences = paths.preferences()
    if (!Files.notExists(preferences, NOFOLLOW_LINKS)) {
        return@runCatching DesktopPreferencesStore(preferences).onboardingPending()
    }
    !legacySetupExists() &&
        listOf(
            paths.warpProfiles(),
            paths.routingPolicy(),
            paths.masqueProfile(),
            paths.fptnToken(),
            paths.masterDns(),
            paths.byeDpi(),
            paths.subscriptions(),
            paths.urNetwork(),
        ).all { Files.notExists(it, NOFOLLOW_LINKS) }
}.getOrDefault(false)

private enum class SetupPage { Language, Intro, Backup, Permissions }

/**
 * Android onboarding_body_3 lists Android-only permissions (notifications, VpnService, battery);
 * on a PC the system network service or helper is what needs rights, so only this text differs.
 */
internal const val DESKTOP_ONBOARDING_PERMISSIONS_BODY =
    "Для настройки VPN нужны системные права. Ozero использует установленную сетевую службу " +
        "или системный помощник. Запускайте приложение от обычного пользователя."

@Composable
internal fun DesktopOnboardingScreen(
    importBusy: Boolean,
    importMessage: String?,
    onImport: () -> Unit,
    languageTag: String? = null,
    onLanguageSelect: (String?) -> Unit = {},
    onComplete: () -> Boolean,
) {
    val pager = rememberPagerState(pageCount = { SetupPage.entries.size })
    val scope = rememberCoroutineScope()
    var saveFailed by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxSize().testTag("onboarding").padding(24.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        HorizontalPager(
            state = pager,
            userScrollEnabled = false,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) { index ->
            when (SetupPage.entries[index]) {
                SetupPage.Language -> SetupLanguage(languageTag, onLanguageSelect)
                SetupPage.Intro -> SetupExplanation(
                    desktopString("onboarding_title_1"),
                    desktopString("onboarding_body_1"),
                )
                SetupPage.Backup -> SetupBackup(importBusy, importMessage, onImport)
                SetupPage.Permissions -> SetupExplanation(
                    desktopString("onboarding_title_3"),
                    DESKTOP_ONBOARDING_PERMISSIONS_BODY,
                )
            }
        }
        if (saveFailed) {
            Text(
                "Не удалось сохранить настройки. Проверьте доступ к настройкам и повторите попытку.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val finish = pager.currentPage == SetupPage.Permissions.ordinal
        val complete = { saveFailed = !onComplete() }
        SetupNavigation(
            finish = finish,
            enabled = !importBusy && !pager.isScrollInProgress,
            onSkip = complete,
            onContinue = {
                if (finish) {
                    complete()
                } else {
                    scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                }
            },
        )
    }
}

@Composable
private fun SetupNavigation(finish: Boolean, enabled: Boolean, onSkip: () -> Unit, onContinue: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val buttons: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedButton(onClick = onSkip, enabled = enabled, modifier = modifier.testTag("onboarding_skip")) {
                Text(desktopString("onboarding_skip"))
            }
            Button(
                onClick = onContinue,
                enabled = enabled,
                modifier = modifier.testTag(if (finish) "onboarding_finish" else "onboarding_next"),
            ) {
                Text(desktopString(if (finish) "onboarding_finish" else "onboarding_next"))
            }
        }
        if (maxWidth < 360.dp || LocalDensity.current.fontScale > 1f) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier.fillMaxWidth()) }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) { buttons(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun SetupExplanation(title: String, description: String) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(description, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 16.dp))
    }
}

@Composable
private fun SetupBackup(busy: Boolean, message: String?, onImport: () -> Unit) {
    val (title, description) = backupSetupText(LocalDesktopLanguageTag.current)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            description,
            modifier = Modifier.testTag("onboarding_backup_description"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = onImport,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("onboarding_import"),
        ) {
            Text(backupImportLabel(LocalDesktopLanguageTag.current))
        }
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (message != null) {
            Text(message, modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun backupImportLabel(language: String): String = when (language) {
    "zh-CN" -> "导入设置"
    "ar" -> "استيراد الإعدادات"
    "fr" -> "Importer les paramètres"
    "hi" -> "सेटिंग्स आयात करें"
    "de" -> "Einstellungen importieren"
    "ja" -> "設定をインポート"
    else -> desktopString("backup_import_button")
}

private fun backupSetupText(language: String): Pair<String, String> = when (language) {
    "en" ->
        "Restore from backup" to
            "If you have an Ozero backup, choose the file to restore available settings."
    "zh-CN" -> "从备份恢复" to "如果您有 Ozero 备份，请选择文件以恢复可用的设置。"
    "es" ->
        "Restaurar desde una copia" to
            "Si tienes una copia de seguridad de Ozero, elige el archivo para restaurar los ajustes disponibles."
    "ar" ->
        "الاستعادة من نسخة احتياطية" to
            "إذا كان لديك ملف نسخ احتياطي من Ozero، فاختره لاستعادة الإعدادات المتاحة."
    "fr" ->
        "Restaurer une sauvegarde" to
            "Si vous avez une sauvegarde Ozero, choisissez le fichier pour restaurer les paramètres disponibles."
    "hi" ->
        "बैकअप से पुनर्स्थापित करें" to
            "यदि आपके पास Ozero का बैकअप है, तो उपलब्ध सेटिंग्स पुनर्स्थापित करने के लिए फ़ाइल चुनें।"
    "pt" ->
        "Restaurar de backup" to
            "Se você tem um backup do Ozero, escolha o arquivo para restaurar as configurações disponíveis."
    "de" ->
        "Aus Sicherung wiederherstellen" to
            "Wenn Sie eine Ozero-Sicherung haben, wählen Sie die Datei, um verfügbare Einstellungen wiederherzustellen."
    "ja" ->
        "バックアップから復元" to
            "Ozero のバックアップがある場合は、ファイルを選択して利用可能な設定を復元してください。"
    else ->
        "Загрузка из резервной копии" to
            "Если у вас есть резервная копия Ozero, выберите файл для восстановления доступных настроек."
}

@Composable
private fun SetupLanguage(currentTag: String?, onSelect: (String?) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text(desktopString("onboarding_language_title"), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            desktopString("onboarding_language_body"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        DesktopStrings.SUPPORTED_TAGS.map { it.ifEmpty { null } }.forEach { tag ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .selectable(selected = currentTag == tag, onClick = { onSelect(tag) }, role = Role.RadioButton)
                    .padding(vertical = 8.dp)
                    .testTag("onboarding_locale_" + (tag ?: "system")),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = currentTag == tag, onClick = { onSelect(tag) })
                Spacer(Modifier.width(12.dp))
                Text(
                    desktopString(desktopLanguageLabelKey(tag)),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}
