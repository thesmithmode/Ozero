package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ru.ozero.app.ui.settings.engines.WarpEmptyCard
import ru.ozero.app.ui.settings.engines.WarpEmptyActions
import ru.ozero.app.ui.settings.engines.WarpHeader
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpGeneratorPreset
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.enginewarp.AwgPreset
import ru.ozero.enginewarp.AwgPresets
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.EndpointPresets
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.draftFromConfig
import java.awt.Desktop
import java.net.URI

internal const val WARP_SELECTED_ENDPOINT_TEST_TAG = "warp-selected-endpoint-value"
internal const val DESKTOP_WARP_RUNTIME_TITLE = "Работа WARP на компьютере"
internal const val DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG = "desktop-warp-settings-scroll"

internal data class WarpInfoLinkEnvironment(
    val canOpenLinks: Boolean,
    val openLink: (URI) -> Unit,
)

internal val LocalWarpInfoLinkEnvironment = staticCompositionLocalOf {
    WarpInfoLinkEnvironment(
        canOpenLinks = desktopCanBrowse(),
        openLink = { Desktop.getDesktop().browse(it) },
    )
}

internal data class WarpProfileActions(
    val onGenerate: () -> Unit,
    val onGenerateFromCyberportal: (DesktopWarpGeneratorPreset) -> Unit = {},
    val onCancelGenerate: () -> Unit,
    val onImport: () -> Unit,
    val onConnect: () -> Unit,
    val onDisconnect: () -> Unit,
    val onCreateCopy: () -> Unit,
    val onSelect: (String) -> Unit,
    val onRename: (String, String) -> Unit,
    val onEdit: (WarpEditDraft) -> Boolean,
    val onDelete: (String) -> Unit,
    val onRetryRuntime: (() -> Unit)? = null,
    val sharedPolicy: Boolean = false,
    val transportControls: @Composable () -> Unit = {},
)

private class WarpProfileDialogs {
    var renameTarget by mutableStateOf<DesktopWarpProfileSlot?>(null)
    var renameValue by mutableStateOf("")
    var editTarget by mutableStateOf<DesktopWarpProfileSlot?>(null)
    var editDraft by mutableStateOf<WarpEditDraft?>(null)
    var editError by mutableStateOf<String?>(null)
    var deleteTarget by mutableStateOf<DesktopWarpProfileSlot?>(null)
    var infoDialogVisible by mutableStateOf(false)
    var cyberportalConsentVisible by mutableStateOf(false)
}

@Composable
internal fun WarpProfileSettingsScreen(
    runtimeSupport: DesktopWarpRuntimeSupport,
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
    actions: WarpProfileActions,
    onBack: () -> Unit = {},
) {
    val sharedPolicy = actions.sharedPolicy
    val selectedSlot = resolveDesktopWarpProfile(profiles, selectedProfileId)
    val inactiveStates = setOf(DesktopWarpConnection.State.STOPPED, DesktopWarpConnection.State.FAILED)
    val inactive = connectionSnapshot.state in inactiveStates
    val noSession = inactive && !connectionSnapshot.sessionPresent && !connectionSnapshot.operationPending
    val canManageProfiles = !sharedPolicy && !registrationInProgress && noSession
    val canConnect = runtimeSupport.canConnect && selectedSlot != null && canManageProfiles
    val canDisconnect = !connectionSnapshot.operationPending && !noSession
    val infoLinkEnvironment = LocalWarpInfoLinkEnvironment.current
    val dialogs = remember { WarpProfileDialogs() }

    Column(modifier = modifier.fillMaxWidth()) {
        WarpHeader(
            title = desktopString("warp_settings_title"),
            backLabel = desktopString("settings_back"),
            infoLabel = desktopString("warp_info_button"),
            onBack = onBack,
            onInfo = { dialogs.infoDialogVisible = true },
        )
        actions.transportControls()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .testTag(DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val errors = listOfNotNull(connectionSnapshot.errorMessage, importError).distinct()
            if (profiles.isNotEmpty()) {
                errors.forEach { message ->
                    Text(
                        text = message,
                        modifier = Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            WarpProfileList(
                profiles = profiles,
                selectedSlot = selectedSlot,
                canManageProfiles = canManageProfiles,
                cooldownRemainingMs = cooldownRemainingMs,
                registrationInProgress = registrationInProgress,
                registrationProgress = registrationProgress,
                registrationCurrent = registrationCurrent,
                registrationTotal = registrationTotal,
                actions = actions,
                dialogs = dialogs,
                error = errors.joinToString("\n").takeIf { it.isNotEmpty() },
            )
            val showControls = profiles.isNotEmpty() || !noSession || connectionSnapshot.errorMessage != null
            if (showControls || !runtimeSupport.canConnect) {
                WarpRuntimeCard(runtimeSupport, connectionSnapshot, actions.onRetryRuntime)
            }
            if (sharedPolicy) {
                Text(SHARED_POLICY_ENGINE_MESSAGE, style = MaterialTheme.typography.bodyMedium)
            } else if (showControls) {
                WarpConnectionButtons(connectionSnapshot, canConnect, canDisconnect, actions)
            }

            if (profiles.isNotEmpty()) {
                OutlinedButton(
                    onClick = actions.onCreateCopy,
                    enabled = selectedSlot != null && canManageProfiles,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = desktopSurfaceOutlinedButtonColors(),
                ) {
                    Text(desktopString("desktop_warp_copy_profile"))
                }
                selectedSlot?.let { WarpSelectedProfileCard(it) }
            }
        }
    }

    WarpProfileDialogContent(dialogs, profiles, canManageProfiles, actions)
    WarpCyberportalConsentDialog(dialogs, canManageProfiles, cooldownRemainingMs, actions)
    WarpProfileInfoDialog(dialogs, infoLinkEnvironment)
}

@Composable
private fun WarpCyberportalConsentDialog(
    dialogs: WarpProfileDialogs,
    canManageProfiles: Boolean,
    cooldownRemainingMs: Long,
    actions: WarpProfileActions,
) {
    if (!dialogs.cyberportalConsentVisible) return
    val russian = LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)
    val enabled = canManageProfiles && cooldownRemainingMs == 0L
    AlertDialog(
        modifier = Modifier.testTag("warp_cyberportal_consent_dialog"),
        onDismissRequest = { dialogs.cyberportalConsentVisible = false },
        title = { Text(if (russian) "Публичный генератор WARP" else "Public WARP generator") },
        text = {
            Text(
                if (russian) {
                    "Сторонний сервер warp-gen.cyb-portal.org получит ваш IP и параметры, создаст приватный " +
                        "ключ и конфигурацию WARP. Профиль будет сохранён на этом устройстве. " +
                        "Продолжайте, только если доверяете сервису."
                } else {
                    "The third-party server warp-gen.cyb-portal.org will receive your IP and settings, then " +
                        "create a private key and WARP configuration. The profile will be saved on this device. " +
                        "Continue only if you trust this service."
                },
            )
        },
        confirmButton = {
            Column {
                WarpGeneratorPresetButton(
                    label = if (russian) "Создать стандартный профиль" else "Create standard profile",
                    enabled = enabled,
                    preset = DesktopWarpGeneratorPreset.DEFAULT,
                    dialogs = dialogs,
                    onGenerate = actions.onGenerateFromCyberportal,
                )
                WarpGeneratorPresetButton(
                    label = if (russian) "Создать профиль AmneziaWG" else "Create AmneziaWG profile",
                    enabled = enabled,
                    preset = DesktopWarpGeneratorPreset.AMNEZIA_ADVANCED,
                    dialogs = dialogs,
                    onGenerate = actions.onGenerateFromCyberportal,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { dialogs.cyberportalConsentVisible = false }) {
                Text(if (russian) "Отмена" else "Cancel")
            }
        },
    )
}

@Composable
private fun WarpGeneratorPresetButton(
    label: String,
    enabled: Boolean,
    preset: DesktopWarpGeneratorPreset,
    dialogs: WarpProfileDialogs,
    onGenerate: (DesktopWarpGeneratorPreset) -> Unit,
) {
    TextButton(
        enabled = enabled,
        onClick = {
            dialogs.cyberportalConsentVisible = false
            onGenerate(preset)
        },
    ) { Text(label) }
}

@Composable
private fun WarpProfileInfoDialog(dialogs: WarpProfileDialogs, environment: WarpInfoLinkEnvironment) {
    if (!dialogs.infoDialogVisible) return
    WarpInfoLinksDialog(
        canOpenLinks = environment.canOpenLinks,
        onDismiss = { dialogs.infoDialogVisible = false },
        onOpenLink = environment.openLink,
    )
}

@Composable
private fun WarpProfileList(
    profiles: List<DesktopWarpProfileSlot>,
    selectedSlot: DesktopWarpProfileSlot?,
    canManageProfiles: Boolean,
    cooldownRemainingMs: Long,
    registrationInProgress: Boolean,
    registrationProgress: String?,
    registrationCurrent: Int,
    registrationTotal: Int,
    actions: WarpProfileActions,
    dialogs: WarpProfileDialogs,
    error: String?,
) {
    val generationControls: @Composable () -> Unit = {
        if (cooldownRemainingMs > 0L) {
            Text(
                text = desktopString("warp_next_generation_in_fmt", formatWarpCooldown(cooldownRemainingMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (registrationInProgress) {
            WarpRegistrationProgressCard(
                progress = registrationProgress,
                current = registrationCurrent,
                total = registrationTotal,
                onCancel = actions.onCancelGenerate,
            )
        } else {
            WarpGenerationActions(
                canGenerate = canManageProfiles && cooldownRemainingMs == 0L,
                canImport = canManageProfiles,
                onGenerate = actions.onGenerate,
                onGenerateFromCyberportal = { dialogs.cyberportalConsentVisible = true },
                onImport = actions.onImport,
                emptyProfile = profiles.isEmpty(),
            )
        }
    }
    if (profiles.isEmpty()) {
        WarpEmptyCard(desktopString("warp_no_config"), error, actions = generationControls)
    } else {
        Text(
            text = desktopString("desktop_warp_profiles"),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = OzeroDesktopPalette.Text,
        )
        profiles.forEach { slot ->
            WarpProfileSlotCard(
                slot = slot,
                selected = slot.id == selectedSlot?.id,
                selectionEnabled = canManageProfiles,
                onSelect = { actions.onSelect(slot.id) },
                onRename = {
                    dialogs.renameValue = slot.name
                    dialogs.renameTarget = slot
                },
                onEdit = {
                    dialogs.editTarget = slot
                    dialogs.editDraft = draftFromConfig(slot.profile.config, slot.id, slot.name)
                    dialogs.editError = null
                },
                onDelete = { dialogs.deleteTarget = slot },
                actionsEnabled = canManageProfiles,
            )
        }
        generationControls()
    }
}

@Composable
private fun WarpConnectionButtons(
    connectionSnapshot: DesktopWarpConnection.Snapshot,
    canConnect: Boolean,
    canDisconnect: Boolean,
    actions: WarpProfileActions,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = actions.onConnect,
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
            onClick = actions.onDisconnect,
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
}

@Composable
private fun WarpProfileDialogContent(
    dialogs: WarpProfileDialogs,
    profiles: List<DesktopWarpProfileSlot>,
    canManageProfiles: Boolean,
    actions: WarpProfileActions,
) {
    dialogs.renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { dialogs.renameTarget = null },
            title = { Text(desktopString("desktop_warp_rename_profile")) },
            text = {
                Column {
                    OutlinedTextField(
                        value = dialogs.renameValue,
                        onValueChange = { dialogs.renameValue = it.take(64) },
                        singleLine = true,
                        label = { Text(desktopString("warp_field_name")) },
                    )
                    if (target !in profiles) {
                        Text(desktopString("desktop_warp_profile_changed"), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canManageProfiles && target in profiles && dialogs.renameValue.isNotBlank(),
                    onClick = {
                        actions.onRename(target.id, dialogs.renameValue)
                        dialogs.renameTarget = null
                    },
                ) {
                    Text(desktopString("warp_edit_save"))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialogs.renameTarget = null }) { Text(desktopString("warp_rename_cancel")) }
            },
        )
    }

    dialogs.editDraft?.let { draft ->
        val editFailed = desktopString("desktop_warp_edit_failed")
        Dialog(
            onDismissRequest = { dialogs.editDraft = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(0.96f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WarpActionIcon(desktopString("warp_rename_cancel"), Icons.AutoMirrored.Filled.ArrowBack, true) {
                            dialogs.editDraft = null
                        }
                        Text(
                            text = desktopString("warp_edit_title"),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        TextButton(
                            enabled = canManageProfiles && profiles.any { it == dialogs.editTarget },
                            onClick = {
                                if (actions.onEdit(draft)) {
                                    dialogs.editDraft = null
                                    dialogs.editError = null
                                } else {
                                    dialogs.editError = editFailed
                                }
                            },
                        ) { Text(desktopString("warp_edit_save")) }
                    }
                    dialogs.editError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 20.dp),
                        )
                    }
                    if (profiles.none { it == dialogs.editTarget }) {
                        Text(
                            desktopString("desktop_warp_profile_changed"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 20.dp),
                        )
                    }
                    WarpDraftFields(draft) { dialogs.editDraft = it }
                }
            }
        }
    }

    dialogs.deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { dialogs.deleteTarget = null },
            title = { Text(desktopString("desktop_warp_delete_profile")) },
            text = {
                Column {
                    Text(desktopString("desktop_warp_delete_profile_message", target.name))
                    if (target !in profiles) {
                        Text(desktopString("desktop_warp_profile_changed"), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canManageProfiles && target in profiles,
                    modifier = Modifier.testTag("warp_delete_confirmation"),
                    onClick = {
                        actions.onDelete(target.id)
                        dialogs.deleteTarget = null
                    },
                ) {
                    Text(desktopString("desktop_route_delete"))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialogs.deleteTarget = null }) { Text(desktopString("warp_rename_cancel")) }
            },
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
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Внешние информационные ресурсы WARP.")
                Text(
                    "Скачайте файл .conf и выберите «Импорт из файла .conf» на экране WARP. " +
                        "Не передавайте файл другим людям — он содержит закрытый ключ.",
                )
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

private fun applyPreset(draft: WarpEditDraft, preset: AwgPreset): WarpEditDraft {
    val p = preset.params
    return draft.copy(
        jc = p.junkPacketCount.toString(),
        jmin = p.junkPacketMinSize.toString(),
        jmax = p.junkPacketMaxSize.toString(),
        s1 = p.initPacketJunkSize.toString(),
        s2 = p.responsePacketJunkSize.toString(),
        h1 = p.initPacketMagicHeader.toString(),
        h2 = p.responsePacketMagicHeader.toString(),
        h3 = p.cookieReplyMagicHeader.toString(),
        h4 = p.transportMagicHeader.toString(),
    )
}

@Composable
private fun WarpPresetRow(name: String, detail: String, tag: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(name)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun WarpDraftFields(draft: WarpEditDraft, onChange: (WarpEditDraft) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WarpDraftField(desktopString("warp_field_name"), draft.name, "warp_edit_name") {
            onChange(draft.copy(name = it))
        }
        WarpDraftSection(desktopString("warp_section_interface")) {
            WarpDraftField(desktopString("warp_field_private_key"), draft.privateKey, "warp_edit_priv") {
                onChange(draft.copy(privateKey = it))
            }
            WarpDraftField(desktopString("warp_field_public_key"), draft.publicKey, "warp_edit_pub") {
                onChange(draft.copy(publicKey = it))
            }
            WarpDraftField(desktopString("warp_field_address_v4"), draft.addressV4, "warp_edit_addr4") {
                onChange(draft.copy(addressV4 = it))
            }
            WarpDraftField(desktopString("warp_field_address_v6"), draft.addressV6, "warp_edit_addr6") {
                onChange(draft.copy(addressV6 = it))
            }
            WarpDraftField(desktopString("warp_field_mtu"), draft.mtu, "warp_edit_mtu") {
                onChange(draft.copy(mtu = it))
            }
        }
        WarpDraftSection(desktopString("warp_field_dns"), dnsPresets = true) {
            DnsPresets.ALL.forEach { preset ->
                val presetDns = preset.servers.joinToString(", ")
                val selected = draft.dns == presetDns
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onChange(draft.copy(dns = presetDns)) },
                        )
                        .testTag("warp_dns_preset_${preset.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = { onChange(draft.copy(dns = presetDns)) },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preset.name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            presetDns,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
        WarpDraftField(desktopString("warp_field_dns"), draft.dns, "warp_edit_dns") {
            onChange(draft.copy(dns = it))
        }
        WarpPeerFields(draft, onChange)
        WarpDraftSection(desktopString("warp_section_awg")) {
            AwgPresets.CLICKABLE.forEach { preset ->
                val next = applyPreset(draft, preset)
                WarpPresetRow(
                    preset.name, "Jc ${next.jc} · Jmin ${next.jmin} · Jmax ${next.jmax}",
                    "warp_tweaks_awg_${preset.id}", draft == next,
                ) { onChange(next) }
            }
            WarpDraftField("Jc", draft.jc, "warp_edit_jc") {
                onChange(draft.copy(jc = it))
            }
            WarpDraftField("Jmin", draft.jmin, "warp_edit_jmin") {
                onChange(draft.copy(jmin = it))
            }
            WarpDraftField("Jmax", draft.jmax, "warp_edit_jmax") {
                onChange(draft.copy(jmax = it))
            }
            WarpDraftField("S1", draft.s1, "warp_edit_s1") {
                onChange(draft.copy(s1 = it))
            }
            WarpDraftField("S2", draft.s2, "warp_edit_s2") {
                onChange(draft.copy(s2 = it))
            }
            WarpDraftField("H1", draft.h1, "warp_edit_h1") {
                onChange(draft.copy(h1 = it))
            }
            WarpDraftField("H2", draft.h2, "warp_edit_h2") {
                onChange(draft.copy(h2 = it))
            }
            WarpDraftField("H3", draft.h3, "warp_edit_h3") {
                onChange(draft.copy(h3 = it))
            }
            WarpDraftField("H4", draft.h4, "warp_edit_h4") {
                onChange(draft.copy(h4 = it))
            }
        }
    }
}

@Composable
private fun WarpDraftSection(
    title: String,
    dnsPresets: Boolean = false,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = if (dnsPresets) Modifier.fillMaxWidth().testTag("warp_dns_presets") else Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Bg1),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(if (dnsPresets) 2.dp else 8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun WarpRuntimeCard(
    runtimeSupport: DesktopWarpRuntimeSupport,
    connection: DesktopWarpConnection.Snapshot,
    onRetry: (() -> Unit)?,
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
                text = if (runtimeSupport.state == DesktopWarpRuntimeState.CHECKING) {
                    runtimeSupport.connectionUnavailableReason
                } else if (runtimeSupport.canConnect) {
                    "Сгенерируйте профиль или импортируйте файл .conf. После подключения Ozero отдельно проверит доступ в интернет."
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
                text = "Состояние: ${connection.statusLabel(LocalDesktopSessionStatus.current)}",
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
            if (runtimeSupport.state == DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY) {
                Text(
                    text = "Что потребуется для подключения:",
                    style = MaterialTheme.typography.labelMedium,
                    color = OzeroDesktopPalette.Text,
                )
            }
            if (runtimeSupport.state == DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY &&
                runtimeSupport.platform != DesktopWarpPlatform.UNSUPPORTED &&
                onRetry != null
            ) {
                OutlinedButton(onClick = onRetry) { Text(desktopString("desktop_recheck_warp_service")) }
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
private fun WarpRegistrationProgressCard(
    progress: String?,
    current: Int,
    total: Int,
    onCancel: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = progress?.let { desktopString("warp_progress_mirror_fmt", it) }
                    ?: desktopString("warp_registering"),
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
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().testTag("warp_cancel_button"),
            ) {
                Text(desktopString("warp_cancel_generation"))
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
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Bg1),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = selected,
                    enabled = selectionEnabled,
                    onClick = onSelect,
                    role = Role.RadioButton,
                )
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null, enabled = selectionEnabled)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = slot.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = slot.profile.config.peerEndpoint,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            WarpActionIcon(desktopString("warp_rename_title"), Icons.Filled.Edit, actionsEnabled, onRename)
            WarpActionIcon(desktopString("desktop_route_edit"), Icons.Filled.Settings, actionsEnabled, onEdit)
            WarpActionIcon(desktopString("desktop_route_delete"), Icons.Filled.Delete, actionsEnabled, onDelete)
        }
    }
}

@Composable
private fun WarpActionIcon(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    IconButton(
        modifier = Modifier.semantics { text = AnnotatedString(label) },
        onClick = onClick,
        enabled = enabled,
    ) {
        Icon(imageVector = icon, contentDescription = null)
    }
}

@Composable
private fun WarpDraftField(label: String, value: String, tag: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag(tag),
        visualTransformation = if (tag == "warp_edit_priv") {
            androidx.compose.ui.text.input.PasswordVisualTransformation()
        } else {
            androidx.compose.ui.text.input.VisualTransformation.None
        },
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
private fun WarpGenerationActions(
    canGenerate: Boolean,
    canImport: Boolean,
    onGenerate: () -> Unit,
    onGenerateFromCyberportal: () -> Unit,
    onImport: () -> Unit,
    emptyProfile: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = if (LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)) {
                "При обычной генерации и подключении без профиля Ozero обращается к сторонним зеркалам, " +
                    "включая адреса cyberportal.workers.dev. " +
                    "Они видят ваш IP и создают приватный ключ WARP. Вы можете импортировать свой профиль."
            } else {
                "Generating a profile or connecting without one contacts third-party mirrors, " +
                    "including hosts under cyberportal.workers.dev. " +
                    "They see your IP and generate your WARP private key. You can import your own profile."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WarpEmptyActions(
            generate = desktopString("warp_generate"),
            importFile = desktopString("warp_import_file"),
            onGenerate = onGenerate,
            onImport = onImport,
            canGenerate = canGenerate,
            canImport = canImport,
            importTag = if (emptyProfile) "warp_import_button_empty" else "warp_import_button",
            extraAction = {
                OutlinedButton(
                    onClick = onGenerateFromCyberportal,
                    enabled = canGenerate,
                    modifier = Modifier.fillMaxWidth().testTag("warp_generate_cyberportal_button"),
                ) {
                    Text(
                        if (LocalDesktopLanguageTag.current.startsWith("ru", ignoreCase = true)) {
                            "Публичный генератор"
                        } else {
                            "Public generator"
                        },
                    )
                }
            },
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

private fun DesktopWarpConnection.Snapshot.statusLabel(sessionStatus: String?): String = when (state) {
    DesktopWarpConnection.State.STOPPED -> "отключён"
    DesktopWarpConnection.State.STARTING -> "запуск"
    DesktopWarpConnection.State.ACTIVE_UNVERIFIED -> "проверка внешнего трафика…"
    DesktopWarpConnection.State.VERIFIED -> buildString {
        append(sessionStatus ?: "подключён")
        if (peerHandshakeConfirmed) append(", handshake подтверждён")
    }
    DesktopWarpConnection.State.STOPPING -> "остановка"
    DesktopWarpConnection.State.FAILED -> if (sessionPresent) "требуется очистка" else "ошибка подключения"
}

private fun maskSecret(value: String): String = if (value.isBlank()) "—" else "••••••••"

@Composable
private fun WarpPeerFields(draft: WarpEditDraft, onChange: (WarpEditDraft) -> Unit) {
    WarpDraftSection("Peer") {
        EndpointPresets.ALL.forEach { preset ->
            WarpPresetRow(
                preset.name,
                preset.endpoint,
                "warp_tweaks_ep_${preset.id}",
                draft.endpoint == preset.endpoint,
            ) {
                onChange(draft.copy(endpoint = preset.endpoint))
            }
        }
        WarpDraftField("Endpoint", draft.endpoint, "warp_edit_endpoint") {
            onChange(draft.copy(endpoint = it))
        }
        Text(
            "На ПК нельзя выбрать отдельный DNS для адреса узла. Поле DNS выше относится к туннелю.",
            style = MaterialTheme.typography.bodySmall,
        )
        WarpDraftField("PublicKey (Peer)", draft.peerPublicKey, "warp_edit_peer_pub") {
            onChange(draft.copy(peerPublicKey = it))
        }
        WarpDraftField(
            "PersistentKeepalive",
            draft.keepalive,
            "warp_edit_keepalive",
        ) { onChange(draft.copy(keepalive = it)) }
    }
}
