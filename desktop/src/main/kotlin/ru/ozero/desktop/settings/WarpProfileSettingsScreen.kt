package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import ru.ozero.app.ui.settings.engines.WarpEditScreen
import ru.ozero.app.ui.settings.engines.WarpInfoDialog
import ru.ozero.app.ui.settings.engines.WarpInfoLabels
import ru.ozero.app.ui.settings.engines.WarpEditorLabels
import ru.ozero.app.ui.settings.engines.WarpEditorPresentation
import ru.ozero.app.ui.settings.engines.WarpProfileCallbacks
import ru.ozero.app.ui.settings.engines.WarpProfilePresentation
import ru.ozero.app.ui.settings.engines.WarpProfileScreen
import ru.ozero.app.ui.settings.engines.WarpProfileScreenLabels
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.draftFromConfig
import java.awt.Desktop
import java.net.URI

internal const val DESKTOP_WARP_RUNTIME_TITLE = "Работа WARP на компьютере"
internal const val DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG = "desktop-warp-settings-scroll"

internal data class WarpInfoLinkEnvironment(
    val openLink: (URI) -> Unit,
)

internal val LocalWarpInfoLinkEnvironment = staticCompositionLocalOf {
    WarpInfoLinkEnvironment(
        openLink = { Desktop.getDesktop().browse(it) },
    )
}

internal data class WarpProfileActions(
    val onGenerate: () -> Unit,
    val onCancelGenerate: () -> Unit,
    val onImport: () -> Unit,
    val onSelect: (String) -> Unit,
    val onEdit: (WarpEditDraft) -> Boolean,
    val onDelete: (String) -> Unit,
    val sharedPolicy: Boolean = false,
    val transportControls: @Composable () -> Unit = {},
)

private class WarpProfileDialogs {
    var editTarget by mutableStateOf<DesktopWarpProfileSlot?>(null)
    var editDraft by mutableStateOf<WarpEditDraft?>(null)
    var editError by mutableStateOf<String?>(null)
    var infoDialogVisible by mutableStateOf(false)
}

@Composable
internal fun WarpProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    profiles: List<DesktopWarpProfileSlot>,
    selectedProfileId: String?,
    importError: String?,
    importSuccessCount: Int = 0,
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
    val infoLinkEnvironment = LocalWarpInfoLinkEnvironment.current
    val dialogs = remember { WarpProfileDialogs() }
    val editFailed = desktopString("desktop_warp_edit_failed")

    dialogs.editDraft?.let { draft ->
        WarpEditScreen(
            title = desktopString("warp_edit_title"),
            saveLabel = desktopString("warp_edit_save"),
            doHLabel = null,
            presentation = desktopWarpEditorPresentation(),
            draft = draft,
            errorMessage = if (profiles.none { it == dialogs.editTarget }) {
                desktopString("desktop_warp_profile_changed")
            } else {
                dialogs.editError
            },
            saveEnabled = canManageProfiles && draft.name.isNotBlank() && profiles.any { it == dialogs.editTarget },
            onDraftChange = { dialogs.editDraft = it },
            onSave = {
                if (actions.onEdit(draft)) {
                    dialogs.editDraft = null
                    dialogs.editError = null
                } else {
                    dialogs.editError = editFailed
                }
            },
            onCancel = { dialogs.editDraft = null },
        )
        return
    }

    val errors = listOfNotNull(connectionSnapshot.errorMessage, importError)
        .filterNot { it == SHARED_POLICY_ENGINE_MESSAGE }.distinct()
    WarpProfileScreen(
        modifier = modifier,
        labels = WarpProfileScreenLabels(
            title = desktopString("warp_settings_title"),
            back = desktopString("settings_back"),
            info = desktopString("warp_info_button"),
            empty = desktopString("warp_no_config"),
            generate = desktopString("warp_generate"),
            importFile = desktopString("warp_import_file"),
            registering = desktopString("warp_registering"),
            cancel = desktopString("warp_cancel_generation"),
            cooldown = if (cooldownRemainingMs > 0L) {
                desktopString("warp_next_generation_in_fmt", formatWarpCooldown(cooldownRemainingMs))
            } else {
                null
            },
        ),
        profiles = profiles.map { slot ->
            WarpProfilePresentation(slot.id, slot.name, slot.profile.config.peerEndpoint, slot.id == selectedSlot?.id)
        },
        callbacks = WarpProfileCallbacks(
            onSelect = actions.onSelect,
            onEdit = { id ->
                profiles.firstOrNull { it.id == id }?.let { slot ->
                    dialogs.editTarget = slot
                    dialogs.editDraft = draftFromConfig(slot.profile.config, slot.id, slot.name)
                    dialogs.editError = null
                }
            },
            onDelete = actions.onDelete,
        ),
        error = errors.joinToString("\n").takeIf { it.isNotEmpty() },
        registering = registrationInProgress,
        progressText = registrationProgress?.let { desktopString("warp_progress_mirror_fmt", it) },
        progressCurrent = registrationCurrent,
        progressTotal = registrationTotal,
        onBack = onBack,
        onInfo = { dialogs.infoDialogVisible = true },
        onGenerate = actions.onGenerate,
        onCancelGenerate = actions.onCancelGenerate,
        onImport = actions.onImport,
        canManage = canManageProfiles,
        canGenerate = canManageProfiles && cooldownRemainingMs == 0L,
        contentHeader = actions.transportControls,
        emptyScrollState = scrollState,
        scrollModifier = Modifier.testTag(DESKTOP_WARP_SETTINGS_SCROLL_TEST_TAG),
        importSuccessCount = importSuccessCount,
    )

    WarpProfileInfoDialog(dialogs, infoLinkEnvironment)
}

@Composable
private fun WarpProfileInfoDialog(dialogs: WarpProfileDialogs, environment: WarpInfoLinkEnvironment) {
    if (!dialogs.infoDialogVisible) return
    WarpInfoDialog(
        labels = WarpInfoLabels(
            title = desktopString("warp_info_title"),
            intro = desktopString("warp_info_intro"),
            close = desktopString("warp_info_close"),
        ),
        onDismiss = { dialogs.infoDialogVisible = false },
        onLinkClick = { url -> runCatching { environment.openLink(URI(url)) } },
    )
}

@Composable
private fun desktopWarpEditorPresentation() = WarpEditorPresentation(
    labels = WarpEditorLabels(
        name = desktopString("warp_field_name"),
        sectionInterface = desktopString("warp_section_interface"),
        fieldPrivateKey = desktopString("warp_field_private_key"),
        fieldPublicKey = desktopString("warp_field_public_key"),
        fieldAddressV4 = desktopString("warp_field_address_v4"),
        fieldAddressV6 = desktopString("warp_field_address_v6"),
        fieldMtu = desktopString("warp_field_mtu"),
        fieldDns = desktopString("warp_field_dns"),
        tweaksEndpointSection = desktopString("warp_tweaks_endpoint_section"),
        sectionPeer = desktopString("warp_section_peer"),
        fieldEndpoint = desktopString("warp_field_endpoint"),
        fieldPeerPublicKey = desktopString("warp_field_peer_public_key"),
        fieldKeepalive = desktopString("warp_field_keepalive"),
        tweaksAwgSection = desktopString("warp_tweaks_awg_section"),
        sectionAwg = desktopString("warp_section_awg"),
    ),
    color = OzeroDesktopPalette.Bg1,
    role = Role.RadioButton,
    maskPrivateKey = true,
)

private fun formatWarpCooldown(milliseconds: Long): String {
    val seconds = ((milliseconds + 999L) / 1_000L).coerceAtLeast(0L)
    return "%02d:%02d".format(seconds / 60L, seconds % 60L)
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
