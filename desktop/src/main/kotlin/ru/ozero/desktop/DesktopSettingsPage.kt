package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorModeSettingsScreen
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopKillSwitchInfo

internal object DesktopSettingsNavTestTags {
    const val SCROLL_CONTAINER = "desktop-settings-list"
    const val SINGBOX = "desktop-settings-nav-singbox"
    const val URNETWORK = "desktop-settings-nav-urnetwork"
    const val MASQUE = "desktop-settings-nav-masque"
    const val WARP = "desktop-settings-nav-warp"
    const val OPERA = "desktop-settings-nav-opera"
}

@Composable
internal fun SettingsPage(
    modifier: Modifier = Modifier,
    scrollState: ScrollState,
    appearance: DesktopSettingsAppearance,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    networkSettings: DesktopNetworkSettings,
    preferencesError: String?,
    onOpenServers: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    // Mirrors app/.../ui/settings/SettingsScreen.kt: same section order, labels and row styles.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .testTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER)
            .padding(vertical = 8.dp),
    ) {
        DesktopAppModeSection(appearance.appMode, appearance.onAppModeSelected)
        SettingsDivider()
        SettingsConnectionSection(
            appMode = appearance.appMode,
            manualEngineId = manualEngineId,
            onManualEngineSelect = onManualEngineSelect,
            onOpenServers = onOpenServers,
            onNavigate = onNavigate,
        )
        SettingsEngineDestinationsSection(onNavigate)
        SettingsNetworkAndAutoStartSection(
            networkSettings = networkSettings,
            autoStartEnabled = autoStartEnabled,
            autoStartUnavailableReason = autoStartUnavailableReason,
            autoStartError = autoStartError,
            onAutoStartToggle = onAutoStartToggle,
            onOpenSplitTunnel = onOpenSplitTunnel,
            onNavigate = onNavigate,
        )
        SettingsHistoryAndBackupSection(preferencesError, onNavigate)
        SettingsAppearanceSection(appearance)
        SettingsAboutSection(onNavigate)
    }
}

@Composable
private fun SettingsConnectionSection(
    appMode: DesktopAppMode,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    onOpenServers: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    val unavailableOnDesktop = "Недоступно в ПК-версии."
    SettingsSectionHeader("Подключение")
    SettingsSubsectionLabel("Режим трафика")
    Text(
        text = "TUN перехватывает трафик системы. Proxy запускает локальный SOCKS5 на этом устройстве; " +
            "после подключения адрес и порт появятся на главном экране для ручной настройки приложений. " +
            unavailableOnDesktop,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(selected = true, label = "TUN / VPN", enabled = false, onClick = {})
    SettingsRadioRow(selected = false, label = "Proxy / SOCKS", enabled = false, onClick = {})
    SettingsSubsectionLabel("Выбор движка")
    Text(
        text = "Авто — Ozero сам выберет лучший",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(
        selected = manualEngineId == null,
        label = "Авто",
        onClick = { onManualEngineSelect(null) },
        testTag = "desktop-settings-engine-auto",
    )
    DesktopEngineOption.entries.forEach { engine ->
        SettingsRadioRow(
            selected = manualEngineId == engine.name,
            label = engine.displayName,
            enabled = engine.name in DESKTOP_SELECTABLE_ENGINE_IDS,
            onClick = { onManualEngineSelect(engine.name) },
            testTag = "desktop-settings-engine-${engine.name.lowercase()}",
        )
    }
    SettingsNavRow("Серверы / Double-hop", "Выбор entry/exit пары и предпросмотр", onClick = onOpenServers)
    if (appMode == DesktopAppMode.EXPERT) {
        SettingsNavRow(
            "Auto-режим",
            "Порядок попыток подключения движков",
            onClick = { onNavigate(SettingsDestination.AutoMode) },
        )
    }
}

@Composable
private fun SettingsEngineDestinationsSection(onNavigate: (SettingsDestination) -> Unit) {
    SettingsDivider()
    SettingsNavRow(
        "ByeDPI args",
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Самостоятельный запуск или цепочка с Sing-box"
        } else {
            "Настройки обхода ТСПУ"
        },
        onClick = { onNavigate(SettingsDestination.ByeDpi) },
    )
    SettingsNavRow(
        "URnetwork",
        "P2P mesh — exit-node",
        onClick = { onNavigate(SettingsDestination.Urnetwork) },
        testTag = DesktopSettingsNavTestTags.URNETWORK,
    )
    SettingsNavRow(
        "WARP",
        "Cloudflare WARP — авто-конфиг",
        onClick = { onNavigate(SettingsDestination.Warp) },
        testTag = DesktopSettingsNavTestTags.WARP,
    )
    SettingsNavRow(
        "WARP 2 (MASQUE)",
        "Сначала зарегистрируйте профиль Cloudflare WARP, затем подключитесь. " +
            "В режиме «Авто» приложение пробует HTTP/3, затем HTTP/2.",
        onClick = { onNavigate(SettingsDestination.Masque) },
        testTag = DesktopSettingsNavTestTags.MASQUE,
    )
    SettingsNavRow(
        "MasterDNS",
        "DNS-туннель — экстренный fallback при недоступности обычных протоколов.",
        onClick = { onNavigate(SettingsDestination.MasterDns) },
    )
    SettingsNavRow(
        "FPTN",
        "SNI Reality туннель — обфускация TLS-handshake",
        onClick = { onNavigate(SettingsDestination.Fptn) },
    )
    SettingsNavRow(
        "Sing-box",
        "VLESS/VMess/Trojan — полный sing-box клиент",
        onClick = { onNavigate(SettingsDestination.Singbox) },
        testTag = DesktopSettingsNavTestTags.SINGBOX,
    )
    SettingsNavRow(
        "Telegram WSS",
        "Когда WSS доступен, Telegram использует WSS. Если WSS недоступен, Telegram работает через WARP, " +
            "как и остальной трафик.",
        onClick = { onNavigate(SettingsDestination.TelegramWss) },
    )
    SettingsNavRow(
        "Opera Proxy",
        "VPN и SOCKS5 через Opera. TCP и DNS через Cloudflare DoH; остальной UDP не поддерживается.",
        onClick = { onNavigate(SettingsDestination.Opera) },
        testTag = DesktopSettingsNavTestTags.OPERA,
    )
    SettingsNavRow(
        "gfVPN",
        "gfVPN пока недоступен в ПК-версии.",
        onClick = { onNavigate(SettingsDestination.GfVpn) },
    )
    SettingsDivider()
}

@Composable
private fun SettingsNetworkAndAutoStartSection(
    networkSettings: DesktopNetworkSettings,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsSectionHeader("Сеть")
    SettingsSwitchRow(
        title = "IPv6",
        summary = desktopIpv6Summary(networkSettings.ipv6.available),
        checked = networkSettings.ipv6.enabled,
        enabled = true,
        onCheckedChange = networkSettings.ipv6.onToggle,
        switchTestTag = "desktop-ipv6-toggle",
    )
    DesktopDnsSettingsEntry(networkSettings.dnsPresetId) { onNavigate(SettingsDestination.Dns) }
    SettingsNavRow(
        "Раздельное туннелирование",
        "Выбор приложений и режим Split-tunnel",
        onClick = onOpenSplitTunnel,
    )
    SettingsDivider()
    SettingsSectionHeader("Безопасность")
    SettingsSwitchRow(
        title = "Автозапуск при загрузке",
        summary = autoStartError
            ?: autoStartUnavailableReason
            ?: "VPN включится автоматически после входа в систему",
        checked = autoStartEnabled,
        enabled = autoStartUnavailableReason == null,
        onCheckedChange = onAutoStartToggle,
    )
    DesktopKillSwitchInfo()
    SettingsDivider()
}

@Composable
private fun SettingsHistoryAndBackupSection(
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsNavRow(
        "Статистика трафика",
        "Сохранённые VPN-сессии со статистикой трафика",
        onClick = { onNavigate(SettingsDestination.TrafficStats) },
    )
    if (preferencesError != null) {
        Text(
            text = preferencesError,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    SettingsDivider()
    SettingsNavRow(
        "Экспорт / Импорт",
        "Сохранить или восстановить все настройки",
        onClick = { onNavigate(SettingsDestination.Backup) },
    )
    SettingsDivider()
}

@Composable
private fun SettingsAppearanceSection(
    appearance: DesktopSettingsAppearance,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DesktopColorModeSettingsScreen(
            selectedMode = appearance.colorMode,
            onModeSelected = appearance.onColorModeSelected,
        )
        appearance.colorModeSaveError?.let { InfoCard(it) }
    }
    SettingsDivider()
}

@Composable
private fun SettingsAboutSection(onNavigate: (SettingsDestination) -> Unit) {
    OutlinedButton(
        onClick = { onNavigate(SettingsDestination.Logs) },
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Text("Логи")
    }
    SettingsDivider()
    SettingsSectionHeader("О приложении")
    SettingsNavRow("О приложении", "", onClick = { onNavigate(SettingsDestination.About) })
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun SettingsSubsectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun SettingsRadioRow(
    selected: Boolean,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    testTag: String? = null,
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .then(testTag?.let { Modifier.testTag(it) } ?: Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(
            text = label,
            modifier = Modifier.padding(start = 12.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTestTag: String? = null,
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.fillMaxWidth(0.78f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha * 0.6f),
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = switchTestTag?.let { Modifier.testTag(it) } ?: Modifier,
        )
    }
}

@Composable
internal fun SettingsNavRow(title: String, summary: String, onClick: () -> Unit, testTag: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .then(if (testTag == null) Modifier else Modifier.testTag(testTag)),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun DesktopAppModeSection(
    currentMode: DesktopAppMode,
    onSelect: (DesktopAppMode) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
    ) {
        Text(
            text = "Режим интерфейса",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        DesktopAppMode.entries.forEach { mode ->
            val isSelected = currentMode == mode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = isSelected,
                        onClick = { onSelect(mode) },
                        role = Role.RadioButton,
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = isSelected, onClick = null)
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    Text(mode.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = mode.hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
) {
    val message = when (destination) {
        SettingsDestination.GfVpn -> GfVpnDesktopRuntimeSupport.USER_NOTICE
        SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI
        SettingsDestination.Urnetwork -> desktopUrnetworkRuntimeNotice(
            UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        )
        SettingsDestination.AutoMode,
        SettingsDestination.ByeDpi,
        SettingsDestination.Dns,
        SettingsDestination.Fptn,
        SettingsDestination.Masque,
        SettingsDestination.MasterDns,
        SettingsDestination.Opera,
        SettingsDestination.Warp,
        SettingsDestination.Singbox,
        SettingsDestination.Logs,
        SettingsDestination.TrafficStats,
        SettingsDestination.Backup,
        SettingsDestination.About -> "Для этого раздела доступен отдельный экран настроек."
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(destination.title, style = MaterialTheme.typography.titleMedium)
        InfoCard(message)
    }
}

internal fun desktopUrnetworkRuntimeNotice(supportedPlatform: Boolean): String = if (supportedPlatform) {
    "Встроенный компонент URnetwork доступен на Windows и Linux x64, но передача трафика через " +
        "удалённую инфраструктуру ещё не проверена. Доступность зависит от условий " +
        "сервиса и учётной записи; перед первым запуском подтвердите условия."
} else {
    "Встроенный компонент URnetwork поддерживается только на Windows и Linux x64; " +
        "на этой системе он недоступен."
}
