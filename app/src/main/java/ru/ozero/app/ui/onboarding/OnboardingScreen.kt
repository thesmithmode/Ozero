package ru.ozero.app.ui.onboarding

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.backup.BackupScreen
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
    SharedOnboardingPager(
        pageIndex = pageIndex,
        enabled = true,
        skipLabel = stringResource(R.string.onboarding_skip),
        nextLabel = stringResource(R.string.onboarding_next),
        finishLabel = stringResource(R.string.onboarding_finish),
        onSkip = onSkip,
        onNext = onNext,
        onFinish = onFinish,
    ) { page ->
        when (page) {
            OnboardingPage.Language -> LanguageStep(currentTag = currentLocaleTag, onSelect = onLocaleSelect)
            OnboardingPage.Intro -> StaticPage(R.string.onboarding_title_1, R.string.onboarding_body_1)
            OnboardingPage.Backup -> BackupImportStep()
            OnboardingPage.Permissions -> StaticPage(R.string.onboarding_title_3, R.string.onboarding_body_3)
        }
    }
}

@Composable
private fun BackupImportStep() {
    Column(modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.Start) {
        Text(text = stringResource(R.string.onboarding_title_2), style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.onboarding_body_2),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(16.dp))
        BackupScreen(
            onBack = {},
            importOnly = true,
            showTopBar = false,
            showWarning = false,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun LanguageStep(
    currentTag: String?,
    onSelect: (String?) -> Unit,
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
    OnboardingLanguage(
        title = stringResource(R.string.onboarding_language_title),
        description = stringResource(R.string.onboarding_language_body),
        locales = locales.map { (tag, res) -> tag to stringResource(res) },
        currentTag = currentTag,
        onSelect = onSelect,
    )
}

@Composable
private fun StaticPage(titleRes: Int, bodyRes: Int) {
    SetupExplanation(stringResource(titleRes), stringResource(bodyRes))
}
