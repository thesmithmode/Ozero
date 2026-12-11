package ru.ozero.desktop.settings

import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Composable
internal fun SingboxProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    profile: SingboxDesktopProfile?,
    profileId: String?,
    savedProfileId: String?,
    importError: String?,
    preferencesError: String?,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    subscriptions: List<DesktopSubscriptionGroup> = emptyList(),
    subscriptionStoreAvailable: Boolean = true,
    refreshingSubscriptionId: String? = null,
    subscriptionError: String? = null,
    anotherSessionActive: Boolean = false,
    onAddSubscription: (String, String) -> Unit = { _, _ -> },
    onEditSubscription: (String, String, String) -> Unit = { _, _, _ -> },
    onRefreshSubscription: (String) -> Unit = {},
    onRefreshAllSubscriptions: () -> Unit = {},
    onRemoveSubscription: (String) -> Unit = {},
    onMoveSubscription: (String, Int) -> Unit = { _, _ -> },
    onAllowInsecureTlsRetry: (String) -> Unit = {},
    onDisableInsecureTls: (String) -> Unit = {},
    onToggleAutoUpdate: (String, Boolean) -> Unit = { _, _ -> },
    selectedSubscriptionProfileId: String? = null,
    chainProfileIds: List<String> = emptyList(),
    onChainProfileToggle: (String, Boolean) -> Unit = { _, _ -> },
    sortSubscriptionProfilesByName: Boolean = false,
    onSubscriptionProfileSortChanged: (Boolean) -> Unit = {},
    onSelectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit = {},
    onSelectImportedProfile: (SingboxDesktopProfile) -> Unit = {},
    onImport: () -> Unit,
    onSaveSelection: () -> Unit,
) {
    val canImport = !anotherSessionActive &&
        connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !connectionSnapshot.operationPending &&
        !connectionSnapshot.disconnecting

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .verticalScroll(scrollState)
            .testTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Импортируйте JSON-профиль или добавьте подписку. Ручной JSON хранится только в памяти. " +
                "Данные подписок сохраняются в приватном файле пользователя.",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
        OutlinedButton(
            onClick = onImport,
            enabled = canImport,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = desktopSurfaceOutlinedButtonColors(),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Text(if (profile == null) "Импортировать JSON-профиль" else "Выбрать другой JSON-профиль")
        }

        DesktopSingboxShareLinkImportSection(
            enabled = canImport,
            onSelectProfile = onSelectImportedProfile,
        )

        importError?.let { ProfileMessageCard(it) }
        preferencesError?.let { ProfileMessageCard(it) }

        if (profile != null && profileId != null) {
            SingboxProfileSummary(
                profile = profile,
                selectionSaved = savedProfileId == profileId,
                subscriptionProfile = subscriptions.any { group ->
                    group.profiles.any { it.profileJson == profile.sourceJson }
                },
                onSaveSelection = onSaveSelection,
            )
        } else if (savedProfileId != null) {
            ProfileMessageCard(
                "Ранее выбран профиль sing-box. Для подключения импортируйте JSON снова: ручной профиль не хранится.",
            )
        } else {
            ProfileMessageCard("Поддерживается sing-box с локальным SOCKS-входом на 127.0.0.1.")
        }

        HorizontalDivider()
        DesktopSubscriptionsSection(
            subscriptions = subscriptions,
            busyGroupId = refreshingSubscriptionId,
            error = subscriptionError,
            enabled = canImport && refreshingSubscriptionId == null && subscriptionStoreAvailable,
            selectedProfileId = selectedSubscriptionProfileId,
            chainProfileIds = chainProfileIds,
            onChainProfileToggle = onChainProfileToggle,
            sortProfilesByName = sortSubscriptionProfilesByName,
            onSortProfilesByName = onSubscriptionProfileSortChanged,
            onAdd = onAddSubscription,
            onEdit = onEditSubscription,
            onRefresh = onRefreshSubscription,
            onRefreshAll = onRefreshAllSubscriptions,
            onRemove = onRemoveSubscription,
            onMove = onMoveSubscription,
            onAllowInsecureTlsRetry = onAllowInsecureTlsRetry,
            onDisableInsecureTls = onDisableInsecureTls,
            onToggleAutoUpdate = onToggleAutoUpdate,
            onSelectProfile = onSelectSubscriptionProfile,
        )
    }
}

internal const val DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG = "desktop-singbox-settings-scroll"
internal const val DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX = "desktop-subscription-remove-"

@Composable
private fun DesktopSingboxShareLinkImportSection(
    enabled: Boolean,
    onSelectProfile: (SingboxDesktopProfile) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var profiles by remember { mutableStateOf(emptyList<DesktopImportedSingboxProfile>()) }
    var skippedUnsupportedCount by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Или вставьте ссылки серверов", style = MaterialTheme.typography.titleMedium)
        Text(
            "Поддерживаются ссылки VLESS, VMess, Trojan и Shadowsocks. " +
                "Можно вставить несколько строк.",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(MAX_SHARE_IMPORT_CHARACTERS) },
            enabled = enabled,
            label = { Text("Ссылки серверов") },
            minLines = 3,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                try {
                    val result = DesktopSingboxShareLinkImporter.parse(text)
                    profiles = result.profiles
                    skippedUnsupportedCount = result.skippedUnsupportedCount
                    text = ""
                    error = null
                } catch (failure: DesktopSingboxShareImportException) {
                    profiles = emptyList()
                    skippedUnsupportedCount = 0
                    error = failure.message
                }
            },
            enabled = enabled && text.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text("Разобрать ссылки")
        }
        error?.let { ProfileMessageCard(it) }
        if (skippedUnsupportedCount > 0) {
            ProfileMessageCard(
                "Пропущено серверов, не поддерживаемых desktop-версией sing-box: $skippedUnsupportedCount.",
            )
        }
        profiles.forEach { imported ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(imported.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        imported.profile.upstreamHosts.joinToString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
                TextButton(
                    onClick = {
                        onSelectProfile(imported.profile)
                        profiles = emptyList()
                    },
                    enabled = enabled,
                    colors = desktopSurfaceTextButtonColors(),
                ) {
                    Text("Выбрать")
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun DesktopSubscriptionsSection(
    subscriptions: List<DesktopSubscriptionGroup>,
    busyGroupId: String?,
    error: String?,
    enabled: Boolean,
    selectedProfileId: String?,
    chainProfileIds: List<String>,
    onChainProfileToggle: (String, Boolean) -> Unit,
    sortProfilesByName: Boolean,
    onSortProfilesByName: (Boolean) -> Unit,
    onAdd: (String, String) -> Unit,
    onEdit: (String, String, String) -> Unit,
    onRefresh: (String) -> Unit,
    onRefreshAll: () -> Unit,
    onRemove: (String) -> Unit,
    onMove: (String, Int) -> Unit,
    onAllowInsecureTlsRetry: (String) -> Unit,
    onDisableInsecureTls: (String) -> Unit,
    onToggleAutoUpdate: (String, Boolean) -> Unit,
    onSelectProfile: (DesktopSubscriptionProfile) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var pendingRemoveId by remember { mutableStateOf<String?>(null) }
    var pendingInsecureRetry by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Подписки sing-box", style = MaterialTheme.typography.titleMedium)
        Text(
            "Добавляйте источники VLESS, VMess, Trojan, Shadowsocks, sing-box JSON или Clash YAML.",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
        when (busyGroupId) {
            ALL_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard("Обновляются все подписки…")
            AUTO_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard("Выполняется автообновление подписок…")
        }
        Text(
            "Профили можно собрать в цепочку: трафик сначала проходит через выбранные узлы, затем через основной.",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        if (selectedProfileId == null) {
            Text(
                "Для цепочки сначала выберите основной профиль из подписки.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(128) },
            enabled = enabled,
            label = { Text("Название") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.take(4096) },
            enabled = enabled,
            label = { Text("URL подписки") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                val currentEditId = editingId
                if (currentEditId == null) {
                    onAdd(name.trim(), url.trim())
                } else {
                    onEdit(currentEditId, name.trim(), url.trim())
                }
                name = ""
                url = ""
                editingId = null
            },
            enabled = enabled && name.isNotBlank() && url.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) { Text(if (editingId == null) "Добавить подписку" else "Сохранить подписку") }
        if (subscriptions.isNotEmpty()) {
            OutlinedButton(
                onClick = onRefreshAll,
                enabled = enabled && busyGroupId == null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = desktopSurfaceOutlinedButtonColors(),
            ) { Text(if (busyGroupId == ALL_SUBSCRIPTIONS_REFRESH_ID) "Обновление подписок…" else "Обновить все") }
        }
        if (subscriptions.any { it.profiles.isNotEmpty() }) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Сортировать серверы по имени", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = sortProfilesByName,
                    onCheckedChange = onSortProfilesByName,
                    enabled = enabled,
                )
            }
        }
        if (editingId != null) {
            TextButton(
                onClick = {
                    editingId = null
                    name = ""
                    url = ""
                },
                enabled = enabled,
                colors = desktopSurfaceTextButtonColors(),
            ) { Text("Отменить изменение") }
        }
        error?.let { ProfileMessageCard(it) }
        if (subscriptions.isEmpty()) {
            ProfileMessageCard("Подписок пока нет. Добавьте URL источника, чтобы загрузить серверы.")
        }
        subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
            HorizontalDivider()
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    group.name,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    subscriptionHost(group.url),
                    style = MaterialTheme.typography.labelSmall,
                    color = OzeroDesktopPalette.Text2,
                )
                Text(
                    "Серверов: ${group.profiles.size}" + subscriptionQuotaLabel(group),
                    style = MaterialTheme.typography.labelSmall,
                    color = OzeroDesktopPalette.Text2,
                )
                if (group.lastUpdated > 0) {
                    Text(
                        "Обновлено: ${DesktopLogTimestampFormatter.format(
                            java.time.Instant.ofEpochMilli(group.lastUpdated),
                        )}",
                        style = MaterialTheme.typography.labelSmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
                if (group.lastUpdated > 0 && group.lastRefreshErrorCode != null) {
                    ProfileMessageCard("Показаны данные предыдущей загрузки: обновить серверы не удалось.")
                }
                if (group.lastAttemptAt > 0) {
                    val attemptResult = if (group.lastRefreshErrorCode == null) "успешно" else "ошибка"
                    Text(
                        "Последняя проверка: ${DesktopLogTimestampFormatter.format(
                            java.time.Instant.ofEpochMilli(group.lastAttemptAt),
                        )} · $attemptResult",
                        style = MaterialTheme.typography.labelSmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
                if (group.expiryDate > 0) {
                    Text(
                        "Подписка до: ${DesktopLogTimestampFormatter.format(
                            java.time.Instant.ofEpochSecond(group.expiryDate),
                        )}",
                        style = MaterialTheme.typography.labelSmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
                group.lastRefreshErrorCode?.let { code ->
                    ProfileMessageCard(subscriptionErrorLabel(code))
                    if (code == "tls_certificate" && !group.allowInsecureTls) {
                        TextButton(
                            onClick = { pendingInsecureRetry = group.id },
                            enabled = enabled,
                            colors = desktopSurfaceTextButtonColors(),
                        ) {
                            Text("Повторить без проверки сертификата")
                        }
                    }
                }
                if (group.allowInsecureTls) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Не проверять сертификат TLS", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = true,
                            onCheckedChange = { checked -> if (!checked) onDisableInsecureTls(group.id) },
                            enabled = enabled,
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            editingId = group.id
                            name = group.name
                            url = group.url
                        },
                        enabled = enabled && busyGroupId == null,
                        colors = desktopSurfaceTextButtonColors(),
                    ) { Text("Изменить") }
                    TextButton(
                        onClick = { onMove(group.id, -1) },
                        modifier = Modifier.semantics {
                            contentDescription = "Переместить подписку «${group.name}» вверх"
                        },
                        enabled = enabled && group.userOrder > 0,
                        colors = desktopSurfaceTextButtonColors(),
                    ) { Text("↑") }
                    TextButton(
                        onClick = { onMove(group.id, 1) },
                        modifier = Modifier.semantics {
                            contentDescription = "Переместить подписку «${group.name}» вниз"
                        },
                        enabled = enabled && group.userOrder < subscriptions.size - 1,
                        colors = desktopSurfaceTextButtonColors(),
                    ) { Text("↓") }
                    TextButton(
                        onClick = { onRefresh(group.id) },
                        enabled = enabled && busyGroupId == null,
                        colors = desktopSurfaceTextButtonColors(),
                    ) { Text(if (busyGroupId == group.id) "Обновление…" else "Обновить") }
                    TextButton(
                        onClick = { pendingRemoveId = group.id },
                        enabled = enabled && busyGroupId == null,
                        modifier = Modifier.testTag("$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX${group.id}"),
                        colors = desktopSurfaceTextButtonColors(),
                    ) { Text("Удалить") }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Обновлять автоматически", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = group.autoUpdate,
                        onCheckedChange = { onToggleAutoUpdate(group.id, it) },
                        enabled = enabled,
                    )
                }
                sortDesktopSubscriptionProfiles(group.profiles, sortProfilesByName).forEach { profile ->
                    SubscriptionProfileRow(
                        profile = profile,
                        selectedProfileId = selectedProfileId,
                        chainOrder = chainProfileIds.indexOf(profile.id),
                        enabled = enabled,
                        onSelect = { onSelectProfile(profile) },
                        onToggleChain = { onChainProfileToggle(profile.id, profile.id !in chainProfileIds) },
                    )
                }
            }
        }
    }
    pendingRemoveId?.let { id ->
        val group = subscriptions.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { pendingRemoveId = null },
            title = { Text("Удалить подписку?") },
            text = {
                Text(
                    if (group == null) {
                        "Источник больше не доступен."
                    } else {
                        "Будут удалены источник «${group.name}» и его сохранённые серверы."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (enabled && group != null) onRemove(id)
                        pendingRemoveId = null
                    },
                    enabled = enabled && group != null,
                ) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoveId = null }) { Text("Отмена") }
            },
        )
    }
    pendingInsecureRetry?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingInsecureRetry = null },
            title = { Text("Отключить проверку TLS?") },
            text = {
                Text(
                    "Сертификат источника не прошёл проверку. Продолжайте только если доверяете этому URL. " +
                        "Трафик к серверу подписки может быть подменён.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onAllowInsecureTlsRetry(id)
                    pendingInsecureRetry = null
                }) {
                    Text("Доверять и повторить")
                }
            },
            dismissButton = { TextButton(onClick = { pendingInsecureRetry = null }) { Text("Отмена") } },
        )
    }
}

internal const val ALL_SUBSCRIPTIONS_REFRESH_ID = "__all_subscriptions__"
internal const val AUTO_SUBSCRIPTIONS_REFRESH_ID = "__auto_subscriptions__"

@Composable
private fun SubscriptionProfileRow(
    profile: DesktopSubscriptionProfile,
    selectedProfileId: String?,
    chainOrder: Int,
    enabled: Boolean,
    onSelect: () -> Unit,
    onToggleChain: () -> Unit,
) {
    val selected = selectedProfileId == profile.id
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier.weight(1f)
                .selectable(
                    selected = selected,
                    enabled = enabled && !selected,
                    role = Role.RadioButton,
                    onClick = onSelect,
                )
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column {
                Text(profile.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (selected) "Выбран" else "Выбрать",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(
            onClick = onToggleChain,
            enabled = enabled && selectedProfileId != null && !selected,
            modifier = Modifier.weight(1f, fill = false),
            colors = desktopSurfaceTextButtonColors(),
        ) {
            Text(if (chainOrder >= 0) "Узел ${chainOrder + 1}" else "Добавить в цепочку")
        }
    }
}

private fun subscriptionHost(url: String): String = runCatching {
    url.toHttpUrl().host
}.getOrDefault("Источник подписки")

private fun subscriptionQuotaLabel(group: DesktopSubscriptionGroup): String = when {
    group.bytesRemaining > 0L -> " · осталось ${group.bytesRemaining / (1024 * 1024)} МБ"
    group.bytesUsed > 0L -> " · использовано ${group.bytesUsed / (1024 * 1024)} МБ"
    else -> ""
}

private fun subscriptionErrorLabel(code: String): String = when (code) {
    "tls_certificate" -> "Не удалось проверить TLS-сертификат подписки."
    "timeout" -> "Истекло время ожидания ответа подписки."
    "dns" -> "Не удалось найти сервер подписки."
    "http" -> "Сервер подписки вернул ошибку HTTP."
    "no_profiles" -> "В подписке не найдены поддерживаемые серверы."
    "body_too_large" -> "Ответ подписки превышает допустимый размер."
    "invalid_url" -> "URL подписки некорректен."
    else -> "Не удалось обновить подписку."
}

@Composable
private fun SingboxProfileSummary(
    profile: SingboxDesktopProfile,
    selectionSaved: Boolean,
    subscriptionProfile: Boolean,
    onSaveSelection: () -> Unit,
) {
    var confirmExport by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf(false) }
    var exportComplete by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (subscriptionProfile) "Сервер из подписки" else "Импортированный профиль",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Локальный SOCKS")
                Text("${profile.socksHost}:${profile.socksPort}")
            }
            Text(
                text = "Серверов маршрута: ${profile.upstreamHosts.size}",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            profile.upstreamHosts.take(MAX_VISIBLE_UPSTREAM_HOSTS).forEach { host ->
                Text(host, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
            }
            if (profile.upstreamHosts.size > MAX_VISIBLE_UPSTREAM_HOSTS) {
                Text(
                    text = "И ещё ${profile.upstreamHosts.size - MAX_VISIBLE_UPSTREAM_HOSTS}",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            Text(
                text = if (subscriptionProfile) {
                    "Данные этого сервера хранятся в приватном файле подписок."
                } else if (selectionSaved) {
                    "Сохранён только безопасный идентификатор. Для восстановления потребуется повторный импорт JSON."
                } else {
                    "Будет сохранён только безопасный идентификатор выбора; JSON и ключи не сохраняются."
                },
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            Button(
                onClick = onSaveSelection,
                enabled = !selectionSaved,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = OzeroDesktopPalette.StateConnected,
                    contentColor = OzeroDesktopPalette.Ink,
                ),
            ) {
                Text(if (selectionSaved) "Выбор сохранён" else "Сохранить выбранный профиль")
            }
            OutlinedButton(
                onClick = {
                    confirmExport = true
                    exportError = false
                    exportComplete = false
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text("Экспортировать JSON-профиль")
            }
            if (exportError) {
                ProfileMessageCard("Не удалось экспортировать профиль. Выберите доступное место и повторите попытку.")
            }
            if (exportComplete) ProfileMessageCard("JSON-профиль экспортирован.")
        }
    }
    if (confirmExport) {
        AlertDialog(
            onDismissRequest = { confirmExport = false },
            title = { Text("Экспортировать профиль sing-box?") },
            text = {
                Text("JSON-файл содержит адреса серверов и данные аутентификации. Храните его в безопасном месте.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmExport = false
                        val chooser = JFileChooser().apply {
                            dialogTitle = "Экспорт профиля sing-box"
                            fileFilter = FileNameExtensionFilter("Профиль sing-box (*.json)", "json")
                            selectedFile = File("sing-box-profile.json")
                        }
                        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                            val selected = chooser.selectedFile.toPath()
                            val destination = if (selected.fileName.toString().endsWith(".json", ignoreCase = true)) {
                                selected
                            } else {
                                selected.resolveSibling(selected.fileName.toString() + ".json")
                            }
                            val result = runCatching {
                                DesktopSingboxProfileExport().write(destination, profile.sourceJson)
                            }
                            exportError = result.isFailure
                            exportComplete = result.isSuccess
                        }
                    },
                ) {
                    Text("Выбрать файл")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExport = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun ProfileMessageCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

private const val MAX_VISIBLE_UPSTREAM_HOSTS = 5
private const val MAX_SHARE_IMPORT_CHARACTERS = 256 * 1024
