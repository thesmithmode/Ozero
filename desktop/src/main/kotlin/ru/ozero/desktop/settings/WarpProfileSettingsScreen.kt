package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.net.URI
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.draftFromConfig

internal const val WARP_SELECTED_ENDPOINT_TEST_TAG = "warp-selected-endpoint-value"
internal const val DESKTOP_WARP_RUNTIME_TITLE = "Работа WARP на компьютере"
internal const val DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG = "desktop-warp-settings-scroll"

internal data class WarpInfoLinkEnvironment(
    val canOpenLinks: Boolean,
    val openLink: (URI) -> Unit,
)

internal val LocalWarpInfoLinkEnvironment = staticCompositionLocalOf {
    WarpInfoLinkEnvironment(
        canOpenLinks = Desktop.isDesktopSupported() &&
            runCatching { Desktop.getDesktop().isSupported(Desktop.Action.BROWSE) }.getOrDefault(false),
        openLink = { Desktop.getDesktop().browse(it) },
    )
}

@Composable
internal fun WarpProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    profiles: List<DesktopWarpProfileSlot>,
    selectedProfileId: String?,
    importError: String?,
    connectionSnapshot: DesktopWarpConnection.Snapshot,
    registrationInProgress: Boolean,
    registrationProgress: String?,
    registrationCurrent: Int,
    registrationTotal: Int,
    cooldownRemainingMs: Long,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onImport: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onCreateCopy: () -> Unit,
    onSelect: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onEdit: (WarpEditDraft) -> Boolean,
    onDelete: (String) -> Unit,
) {
    val runtimeSupport = remember { DesktopWarpSupport.current() }
    val selectedSlot = resolveDesktopWarpProfile(profiles, selectedProfileId)
    val inactiveStates = setOf(DesktopWarpConnection.State.STOPPED, DesktopWarpConnection.State.FAILED)
    val inactive = connectionSnapshot.state in inactiveStates
    val noSession = inactive && !connectionSnapshot.sessionPresent && !connectionSnapshot.operationPending
    val canManageProfiles = !registrationInProgress && noSession
    val canConnect = runtimeSupport.canConnect && selectedSlot != null && canManageProfiles
    val canDisconnect = !connectionSnapshot.operationPending && !noSession
    val infoLinkEnvironment = LocalWarpInfoLinkEnvironment.current
    var renameTarget by remember { mutableStateOf<DesktopWarpProfileSlot?>(null) }
    var renameValue by remember { mutableStateOf("") }
    var editDraft by remember { mutableStateOf<WarpEditDraft?>(null) }
    var editError by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<DesktopWarpProfileSlot?>(null) }
    var infoDialogVisible by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .testTag(DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        WarpRuntimeCard(runtimeSupport, connectionSnapshot)
        (connectionSnapshot.errorMessage ?: importError)?.let { WarpMessageCard(it, isError = true) }
        OutlinedButton(
            onClick = { infoDialogVisible = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = desktopSurfaceOutlinedButtonColors(),
        ) {
            Text("Информация о WARP")
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onConnect,
                enabled = canConnect,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
            ) {
                Text(
                    if (connectionSnapshot.state ==
                        DesktopWarpConnection.State.STARTING
                    ) {
                        "Подключение…"
                    } else {
                        "Подключить"
                    }
                )
            }
            OutlinedButton(
                onClick = onDisconnect,
                enabled = canDisconnect,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
                colors = desktopSurfaceOutlinedButtonColors(),
            ) {
                Text(
                    if (connectionSnapshot.state ==
                        DesktopWarpConnection.State.STOPPING
                    ) {
                        "Отключение…"
                    } else {
                        "Отключить"
                    }
                )
            }
        }

        if (profiles.isEmpty()) {
            WarpEmptyProfileCard()
        } else {
            Text(
                text = "Профили",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Text,
            )
            profiles.forEach { slot ->
                WarpProfileSlotCard(
                    slot = slot,
                    selected = slot.id == selectedSlot?.id,
                    selectionEnabled = canManageProfiles,
                    onSelect = { onSelect(slot.id) },
                    onRename = {
                        renameValue = slot.name
                        renameTarget = slot
                    },
                    onEdit = {
                        editDraft = draftFromConfig(slot.profile.config, slot.id, slot.name)
                        editError = null
                    },
                    onDelete = { deleteTarget = slot },
                    actionsEnabled = canManageProfiles,
                )
            }
            selectedSlot?.let { WarpSelectedProfileCard(it) }
        }

        if (cooldownRemainingMs > 0L) {
            Text(
                text = "Следующая генерация через ${formatWarpCooldown(cooldownRemainingMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        if (registrationInProgress) {
            WarpRegistrationProgressCard(
                progress = registrationProgress,
                current = registrationCurrent,
                total = registrationTotal,
                onCancel = onCancelGenerate,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = if (registrationInProgress) onCancelGenerate else onGenerate,
                enabled = registrationInProgress || cooldownRemainingMs == 0L,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
            ) {
                if (registrationInProgress) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Отменить генерацию")
                    }
                } else {
                    Text("Сгенерировать")
                }
            }
            WarpImportButton(
                onImport = onImport,
                label = "Импорт .conf",
                modifier = Modifier.weight(1f),
                enabled = canManageProfiles,
            )
        }
        if (profiles.isNotEmpty()) {
            OutlinedButton(
                onClick = onCreateCopy,
                enabled = selectedSlot != null && canManageProfiles,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = desktopSurfaceOutlinedButtonColors(),
            ) {
                Text("Создать копию")
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Переименовать профиль") },
            text = {
                OutlinedTextField(
                    value = renameValue,
                    onValueChange = { renameValue = it.take(64) },
                    singleLine = true,
                    label = { Text("Название") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameValue.isNotBlank(),
                    onClick = {
                        onRename(target.id, renameValue)
                        renameTarget = null
                    },
                ) {
                    Text("Сохранить")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Отмена") }
            },
        )
    }

    editDraft?.let { draft ->
        AlertDialog(
            onDismissRequest = { editDraft = null },
            title = { Text("Редактировать WARP-профиль") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    editError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    WarpDraftField("Название", draft.name) { editDraft = draft.copy(name = it) }
                    WarpDraftSection("Interface") {
                        WarpDraftField("PrivateKey", draft.privateKey) { editDraft = draft.copy(privateKey = it) }
                        WarpDraftField("PublicKey", draft.publicKey) { editDraft = draft.copy(publicKey = it) }
                        WarpDraftField("Address IPv4", draft.addressV4) { editDraft = draft.copy(addressV4 = it) }
                        WarpDraftField("Address IPv6", draft.addressV6) { editDraft = draft.copy(addressV6 = it) }
                        WarpDraftField("MTU", draft.mtu) { editDraft = draft.copy(mtu = it) }
                    }
                    WarpDraftSection("DNS") {
                        DnsPresets.ALL.forEach { preset ->
                            val presetDns = preset.servers.joinToString(", ")
                            val selected = draft.dns == presetDns
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        role = Role.RadioButton,
                                        onClick = { editDraft = draft.copy(dns = presetDns) },
                                    )
                                    .testTag("warp_dns_preset_${preset.id}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = { editDraft = draft.copy(dns = presetDns) },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(preset.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        presetDns,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OzeroDesktopPalette.Text2,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                        WarpDraftField("Пользовательские DNS", draft.dns) { editDraft = draft.copy(dns = it) }
                    }
                    WarpDraftSection("Peer") {
                        WarpDraftField("Endpoint", draft.endpoint) { editDraft = draft.copy(endpoint = it) }
                        WarpDraftField("PublicKey", draft.peerPublicKey) { editDraft = draft.copy(peerPublicKey = it) }
                        WarpDraftField(
                            "PersistentKeepalive",
                            draft.keepalive,
                        ) { editDraft = draft.copy(keepalive = it) }
                    }
                    WarpDraftSection("AmneziaWG") {
                        WarpDraftField("Jc", draft.jc) { editDraft = draft.copy(jc = it) }
                        WarpDraftField("Jmin", draft.jmin) { editDraft = draft.copy(jmin = it) }
                        WarpDraftField("Jmax", draft.jmax) { editDraft = draft.copy(jmax = it) }
                        WarpDraftField("S1", draft.s1) { editDraft = draft.copy(s1 = it) }
                        WarpDraftField("S2", draft.s2) { editDraft = draft.copy(s2 = it) }
                        WarpDraftField("H1", draft.h1) { editDraft = draft.copy(h1 = it) }
                        WarpDraftField("H2", draft.h2) { editDraft = draft.copy(h2 = it) }
                        WarpDraftField("H3", draft.h3) { editDraft = draft.copy(h3 = it) }
                        WarpDraftField("H4", draft.h4) { editDraft = draft.copy(h4 = it) }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canManageProfiles,
                    onClick = {
                        if (onEdit(draft)) {
                            editDraft = null
                            editError = null
                        } else {
                            editError = "Проверьте значения и сохранение профиля."
                        }
                    },
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { editDraft = null }) { Text("Отмена") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Удалить профиль?") },
            text = { Text("«${target.name}» будет удалён из сохранённых профилей на этом устройстве.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(target.id)
                        deleteTarget = null
                    },
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Отмена") }
            },
        )
    }

    if (infoDialogVisible) {
        WarpInfoLinksDialog(
            canOpenLinks = infoLinkEnvironment.canOpenLinks,
            onDismiss = { infoDialogVisible = false },
            onOpenLink = infoLinkEnvironment.openLink,
        )
    }
}

private data class WarpInfoLink(val label: String, val url: String, val testTag: String)

private val WARP_INFO_LINKS = listOf(
    WarpInfoLink("WireGuard и WARP", "https://ptechgithub.github.io/wg/", "warp_info_wireguard"),
    WarpInfoLink("Зеркала регистрации", "https://warp-mirrors.vercel.app/", "warp_info_mirrors"),
)

@Composable
private fun WarpInfoLinksDialog(
    canOpenLinks: Boolean,
    onDismiss: () -> Unit,
    onOpenLink: (URI) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Информация о WARP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Внешние информационные ресурсы WARP.")
                WARP_INFO_LINKS.forEach { link ->
                    TextButton(
                        onClick = { runCatching { onOpenLink(URI(link.url)) } },
                        enabled = canOpenLinks,
                        modifier = Modifier.fillMaxWidth().testTag(link.testTag),
                    ) {
                        Text(link.label)
                    }
                }
                if (!canOpenLinks) {
                    Text(
                        "Система не позволяет открывать ссылки из Ozero.",
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun WarpDraftSection(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, color = OzeroDesktopPalette.Aqua, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun WarpRuntimeCard(
    runtimeSupport: DesktopWarpRuntimeSupport,
    connection: DesktopWarpConnection.Snapshot,
) {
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
                text = if (runtimeSupport.canConnect) DESKTOP_WARP_RUNTIME_TITLE else "Импорт профиля",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Aqua,
            )
            Text(
                text = if (runtimeSupport.canConnect) {
                    "Новый WARP-профиль можно получить через HTTPS-источники регистрации. Конфигурация проверяется по ключу Cloudflare и маршрутам полного туннеля. Linux runtime подтверждает handshake с peer; доступ внешнего трафика проверяется отдельно."
                } else {
                    "WARP-профили можно зарегистрировать, импортировать, копировать и просматривать. Для подключения не выполнены системные требования."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                text = desktopWarpProfileStorageDescription(runtimeSupport.platform),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                text = "Платформа: ${runtimeSupport.platformLabel()}",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
            Text(
                text = "Состояние: ${connection.statusLabel()}",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text,
            )
            connection.activeProfileName?.let {
                Text(
                    "Профиль туннеля: $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            if (!runtimeSupport.canConnect) {
                Text(
                    text = "Что потребуется для подключения:",
                    style = MaterialTheme.typography.labelMedium,
                    color = OzeroDesktopPalette.Text,
                )
            }
            runtimeSupport.missingRequirements.forEach { requirement ->
                Text(
                    text = "• $requirement",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
        }
    }
}

@Composable
private fun WarpEmptyProfileCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Конфиг ещё не добавлен", style = MaterialTheme.typography.titleMedium)
            Text(
                text =
                "Сгенерируйте конфигурацию WARP автоматически или импортируйте .conf. " +
                    "После добавления можно выбирать, переименовывать и удалять профили.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
}

@Composable
private fun WarpRegistrationProgressCard(
    progress: String?,
    current: Int,
    total: Int,
    onCancel: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = progress?.let { "Зеркало $it" } ?: "Получаем конфиг WARP с зеркал… (до 90 секунд)",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text,
            )
            if (total > 0) {
                LinearProgressIndicator(
                    progress = { (current.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            TextButton(
                onClick = onCancel,
                modifier = Modifier.align(Alignment.End),
                colors = desktopSurfaceTextButtonColors(),
            ) {
                Text("Отменить генерацию")
            }
        }
    }
}

private fun formatWarpCooldown(milliseconds: Long): String {
    val seconds = ((milliseconds + 999L) / 1_000L).coerceAtLeast(0L)
    return "%02d:%02d".format(seconds / 60L, seconds % 60L)
}

@Composable
private fun WarpProfileSlotCard(
    slot: DesktopWarpProfileSlot,
    selected: Boolean,
    selectionEnabled: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    actionsEnabled: Boolean,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selected,
                        enabled = selectionEnabled,
                        onClick = onSelect,
                        role = Role.RadioButton,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = slot.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = OzeroDesktopPalette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = slot.profile.config.peerEndpoint,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = OzeroDesktopPalette.Text2,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    enabled = actionsEnabled,
                    onClick = onRename,
                    colors = desktopSurfaceTextButtonColors(),
                ) { Text("Переименовать") }
                TextButton(
                    enabled = actionsEnabled,
                    onClick = onEdit,
                    colors = desktopSurfaceTextButtonColors(),
                ) { Text("Изменить") }
                TextButton(
                    enabled = actionsEnabled,
                    onClick = onDelete,
                    colors = desktopSurfaceTextButtonColors(),
                ) { Text("Удалить") }
            }
        }
    }
}

@Composable
private fun WarpDraftField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
}

@Composable
private fun WarpSelectedProfileCard(slot: DesktopWarpProfileSlot) {
    val config = slot.profile.config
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
                text = slot.name,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            WarpField("PrivateKey", maskSecret(config.privateKey))
            WarpField("Account license", maskSecret(config.accountLicense))
            WarpField(
                "Endpoint",
                config.peerEndpoint,
                monospace = true,
                valueModifier = Modifier.testTag(WARP_SELECTED_ENDPOINT_TEST_TAG),
            )
            WarpField("Address (IPv4)", config.interfaceAddressV4, monospace = true)
            if (config.interfaceAddressV6.isNotBlank()) {
                WarpField("Address (IPv6)", config.interfaceAddressV6, monospace = true)
            }
            WarpField("DNS", config.dnsServers.joinToString(", "))
            WarpField("MTU", config.mtu.toString())
            WarpField("PersistentKeepalive", "${config.keepaliveSeconds}s")
        }
    }
}

@Composable
private fun WarpField(
    label: String,
    value: String,
    monospace: Boolean = false,
    valueModifier: Modifier = Modifier,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        val displayValue = if (monospace && value.length > 32 && ':' in value) {
            value.replace(":", ":\n")
        } else {
            value
        }
        Text(
            text = displayValue,
            modifier = Modifier.fillMaxWidth().then(valueModifier).clearAndSetSemantics {
                text = AnnotatedString(value)
            },
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                lineBreak = LineBreak.Simple,
            ),
            color = OzeroDesktopPalette.Text,
        )
    }
}

@Composable
private fun WarpImportButton(
    onImport: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    OutlinedButton(
        onClick = onImport,
        enabled = enabled,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = desktopSurfaceOutlinedButtonColors(),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(label)
    }
}

@Composable
private fun WarpMessageCard(message: String, isError: Boolean = false) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else OzeroDesktopPalette.Text2,
        )
    }
}

internal fun desktopWarpProfileStorageDescription(platform: DesktopWarpPlatform): String =
    "Профили сохраняются в приватном локальном хранилище пользователя и входят в " +
        "зашифрованные резервные копии. " +
        when (platform) {
            DesktopWarpPlatform.LINUX_X64 ->
                "На Linux конфигурация для запуска туннеля передаётся системному помощнику."

            DesktopWarpPlatform.WINDOWS_X64 ->
                "На Windows временная конфигурация туннеля защищена системным шифрованием DPAPI на уровне компьютера и удаляется после отключения."

            DesktopWarpPlatform.UNSUPPORTED ->
                "Способ обработки конфигурации зависит от платформы."
        }

private fun DesktopWarpRuntimeSupport.platformLabel(): String = when (platform) {
    DesktopWarpPlatform.LINUX_X64 -> "Linux x64"
    DesktopWarpPlatform.WINDOWS_X64 -> "Windows x64"
    DesktopWarpPlatform.UNSUPPORTED -> "неподдерживаемая платформа"
}

private fun DesktopWarpConnection.Snapshot.statusLabel(): String = when (state) {
    DesktopWarpConnection.State.STOPPED -> "отключён"
    DesktopWarpConnection.State.STARTING -> "запуск"
    DesktopWarpConnection.State.ACTIVE_UNVERIFIED -> if (peerHandshakeConfirmed) {
        "проверка внешнего трафика…"
    } else {
        "проверка внешнего трафика…"
    }
    DesktopWarpConnection.State.VERIFIED -> if (peerHandshakeConfirmed) {
        "подключён, handshake подтверждён"
    } else {
        "подключён"
    }
    DesktopWarpConnection.State.STOPPING -> "остановка"
    DesktopWarpConnection.State.FAILED -> if (sessionPresent) "требуется очистка" else "ошибка подключения"
}

private fun maskSecret(value: String): String = if (value.isBlank()) "—" else "••••••••"
