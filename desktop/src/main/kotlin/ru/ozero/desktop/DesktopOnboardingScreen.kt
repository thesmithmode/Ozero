package ru.ozero.desktop

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ru.ozero.app.ui.onboarding.OnboardingActions
import ru.ozero.app.ui.onboarding.OnboardingLabels
import ru.ozero.app.ui.onboarding.SharedOnboardingScreen
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.desktopLanguageLabelKey
import ru.ozero.desktop.settings.desktopString
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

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
            paths.byeDpi(),
            paths.subscriptions(),
            paths.urNetwork(),
        ).all { Files.notExists(it, NOFOLLOW_LINKS) }
}.getOrDefault(false)

@Composable
internal fun DesktopOnboardingScreen(
    importBusy: Boolean,
    importMessage: String?,
    onImport: ((DesktopBackupPreview) -> Unit) -> Unit,
    languageTag: String? = null,
    onLanguageSelect: (String?) -> Unit = {},
    onComplete: () -> Boolean,
) {
    var pageIndex by remember { mutableStateOf(0) }
    var saveFailed by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val restore = rememberDesktopBackupImport(importBusy, onImport)
    val enabled = !importBusy && restore.picker == null
    LaunchedEffect(importMessage) {
        if (importMessage != null) snackbar.showSnackbar(importMessage)
    }
    val complete = { saveFailed = !onComplete() }
    val locales = DesktopStrings.SUPPORTED_TAGS.map {
        val tag = it.ifEmpty { null }
        tag to desktopString(desktopLanguageLabelKey(tag))
    }
    SharedOnboardingScreen(
        pageIndex = pageIndex,
        currentLocaleTag = languageTag,
        locales = locales,
        labels = OnboardingLabels(
            languageTitle = desktopString("onboarding_language_title"),
            languageBody = desktopString("onboarding_language_body"),
            introTitle = desktopString("onboarding_title_1"),
            introBody = desktopString("onboarding_body_1"),
            backupTitle = desktopString("onboarding_title_2"),
            backupBody = desktopString("onboarding_body_2"),
            permissionsTitle = desktopString("onboarding_title_3"),
            permissionsBody = desktopString("onboarding_body_3"),
            skip = desktopString("onboarding_skip"),
            next = desktopString("onboarding_next"),
            finish = desktopString("onboarding_finish"),
            backupScreenTitle = desktopString("backup_title"),
            backupImport = desktopString("backup_import_button"),
            backupExport = desktopString("backup_export_button"),
        ),
        actions = OnboardingActions(onLanguageSelect, { pageIndex++ }, complete, complete, restore.request),
        busy = importBusy,
        importEnabled = enabled,
        navigationEnabled = enabled,
        importPicker = restore.picker,
        snackbar = snackbar,
        error = if (saveFailed) desktopString("desktop_onboarding_save_failed") else null,
    )
}
