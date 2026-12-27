package ru.ozero.app.ui.onboarding

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.backup.OnboardingBackupController
import ru.ozero.app.ui.backup.OnboardingBackupDialogs
import ru.ozero.app.ui.backup.rememberOnboardingBackupController
import ru.ozero.app.ui.settings.LocaleApplier

@Composable
fun OnboardingScreen(
    onCompleted: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val currentLocale by viewModel.currentLocale.collectAsStateWithLifecycle()
    LaunchedEffect(state.completed) {
        if (state.completed) onCompleted()
    }
    OnboardingContent(
        pageIndex = state.pageIndex,
        currentLocaleTag = currentLocale,
        onLocaleSelect = viewModel::onLocaleSelect,
        onNext = viewModel::onNext,
        onSkip = viewModel::onSkip,
        onFinish = viewModel::onFinish,
    )
}

@Composable
fun OnboardingContent(
    pageIndex: Int,
    currentLocaleTag: String?,
    onLocaleSelect: (String?) -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
) {
    val backup = if (pageIndex == 2) rememberOnboardingBackupController() else null
    OnboardingContentInternal(pageIndex, currentLocaleTag, onLocaleSelect, onNext, onSkip, onFinish, backup)
    if (backup != null) OnboardingBackupDialogs(backup)
}

@Composable
internal fun OnboardingContentInternal(
    pageIndex: Int,
    currentLocaleTag: String?,
    onLocaleSelect: (String?) -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
    backup: OnboardingBackupController?,
) {
    val allLocales = remember {
        listOf(
            null to R.string.settings_language_system,
            "ru" to R.string.settings_language_ru,
            "en" to R.string.settings_language_en,
            "zh-CN" to R.string.settings_language_zh_cn,
            "es" to R.string.settings_language_es,
            "ar" to R.string.settings_language_ar,
            "fr" to R.string.settings_language_fr,
            "hi" to R.string.settings_language_hi,
            "pt" to R.string.settings_language_pt,
            "de" to R.string.settings_language_de,
            "ja" to R.string.settings_language_ja,
        )
    }
    val supported = LocaleApplier.SUPPORTED_TAGS.toSet()
    val locales = allLocales.filter { (tag, _) -> (tag ?: "") in supported }
        .map { (tag, res) -> tag to stringResource(res) }
    val fallbackSnackbar = remember { SnackbarHostState() }
    SharedOnboardingScreen(
        pageIndex = pageIndex,
        currentLocaleTag = currentLocaleTag,
        locales = locales,
        labels = OnboardingLabels(
            languageTitle = stringResource(R.string.onboarding_language_title),
            languageBody = stringResource(R.string.onboarding_language_body),
            introTitle = stringResource(R.string.onboarding_title_1),
            introBody = stringResource(R.string.onboarding_body_1),
            backupTitle = stringResource(R.string.onboarding_title_2),
            backupBody = stringResource(R.string.onboarding_body_2),
            permissionsTitle = stringResource(R.string.onboarding_title_3),
            permissionsBody = stringResource(R.string.onboarding_body_3),
            skip = stringResource(R.string.onboarding_skip),
            next = stringResource(R.string.onboarding_next),
            finish = stringResource(R.string.onboarding_finish),
            backupScreenTitle = stringResource(R.string.backup_title),
            backupImport = stringResource(R.string.backup_import_button),
            backupExport = stringResource(R.string.backup_export_button),
        ),
        actions = OnboardingActions(onLocaleSelect, onNext, onSkip, onFinish, backup?.onImport ?: {}),
        busy = backup?.busy ?: false,
        importEnabled = backup?.enabled ?: true,
        navigationEnabled = true,
        snackbar = backup?.snackbar ?: fallbackSnackbar,
    )
}
