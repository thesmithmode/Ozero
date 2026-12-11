package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.launch
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore

internal fun shouldShowDesktopOnboarding(
    paths: DesktopPaths = DesktopPaths.current,
    legacyModeExists: () -> Boolean = { DesktopPreferencesStore.hasLegacyAppMode() },
): Boolean = runCatching {
    val preferences = paths.preferences()
    if (!Files.notExists(preferences, NOFOLLOW_LINKS)) {
        return@runCatching DesktopPreferencesStore(preferences).onboardingPending()
    }
    !legacyModeExists() &&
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

private enum class SetupPage { Intro, Backup, Permissions, Mode }

@Composable
internal fun DesktopOnboardingScreen(
    initialMode: DesktopAppMode,
    importBusy: Boolean,
    importMessage: String?,
    onImport: () -> Unit,
    onComplete: (DesktopAppMode) -> Boolean,
) {
    val pager = rememberPagerState(pageCount = { SetupPage.entries.size })
    val scope = rememberCoroutineScope()
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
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
                SetupPage.Intro -> SetupExplanation(
                    "Зачем Ozero",
                    "Ozero помогает выбрать маршрут для интернет-трафика. Обфускация работает локально " +
                        "на вашем устройстве или через публичную инфраструктуру третьих лиц.",
                )
                SetupPage.Backup -> SetupBackup(importBusy, importMessage, onImport)
                SetupPage.Permissions -> SetupExplanation(
                    "Запрос необходимых разрешений",
                    "Для настройки VPN нужны системные права. Ozero использует установленную сетевую службу " +
                        "или системный помощник. Запускайте приложение от обычного пользователя.",
                )
                SetupPage.Mode -> SetupMode(mode) { mode = it }
            }
        }
        if (saveFailed) {
            Text(
                "Не удалось сохранить режим. Проверьте доступ к настройкам и повторите попытку.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val finish = pager.currentPage == SetupPage.Mode.ordinal
        val complete = { saveFailed = !onComplete(mode) }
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
                Text("Пропустить")
            }
            Button(
                onClick = onContinue,
                enabled = enabled,
                modifier = modifier.testTag(if (finish) "onboarding_finish" else "onboarding_next"),
            ) {
                Text(if (finish) "Начать" else "Далее")
            }
        }
        if (maxWidth < 360.dp || LocalDensity.current.fontScale > 1f) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier.fillMaxWidth()) }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) { buttons(Modifier) }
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
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Загрузка из резервной копии", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "Если у вас есть зашифрованная копия Ozero для ПК, можно восстановить настройки и профили. " +
                "Импорт заменит текущие данные. Автоподключение останется выключенным. " +
                "Для URnetwork нужно отдельно принять условия.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = onImport,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("onboarding_import"),
        ) {
            Text("Импортировать из резервной копии")
        }
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (message != null) {
            Text(message, modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SetupMode(mode: DesktopAppMode, onSelect: (DesktopAppMode) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Выберите режим", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "Можно изменить в любой момент в Настройках.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        SetupModeCard(DesktopAppMode.SIMPLE, mode == DesktopAppMode.SIMPLE, onSelect)
        Spacer(Modifier.height(12.dp))
        SetupModeCard(DesktopAppMode.EXPERT, mode == DesktopAppMode.EXPERT, onSelect)
        Spacer(Modifier.height(14.dp))
        SetupModeHint()
    }
}

@Composable
private fun SetupModeCard(mode: DesktopAppMode, selected: Boolean, onSelect: (DesktopAppMode) -> Unit) {
    val simple = mode == DesktopAppMode.SIMPLE
    val accent = Color(0xFF63F5E4)
    val border = if (selected) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    val bg = Brush.verticalGradient(
        listOf(
            MaterialTheme.colorScheme.surface.copy(alpha = if (selected) 0.9f else 0.7f),
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (selected) 0.5f else 0.35f),
        ),
    )
    val features = if (simple) {
        listOf("Автоматический выбор маршрутов", "Оптимально для большинства пользователей")
    } else {
        listOf("Ручная настройка правил и маршрутов", "Для опытных пользователей")
    }
    Card(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, onClick = { onSelect(mode) }, role = Role.RadioButton)
            .testTag(if (simple) "onboarding_mode_simple" else "onboarding_mode_expert"),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        border = BorderStroke(1.dp, border),
    ) {
        Column(Modifier.background(bg).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, onClick = { onSelect(mode) })
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(mode.title, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        mode.hint,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(if (simple) Icons.Filled.Star else Icons.Filled.Settings, null, Modifier.size(22.dp))
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = border.copy(alpha = 0.35f))
            Spacer(Modifier.height(12.dp))
            features.forEach { feature ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                    Icon(
                        if (simple) Icons.Filled.CheckCircle else Icons.Filled.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (simple) accent else MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        feature,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupModeHint() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        ),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        ),
    ) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Filled.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "Подсказка",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "В любой момент вы можете сменить режим в Настройках приложения.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
