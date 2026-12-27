package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.engines.MasqueChoice
import ru.ozero.app.ui.settings.engines.MasqueLabels
import ru.ozero.app.ui.settings.engines.MasqueScreenContent
import ru.ozero.desktop.engines.masque.MasqueTransport

data class DesktopMasqueHeader(
    val onBack: () -> Unit = {},
    val content: @Composable () -> Unit = {},
)

@Composable
fun DesktopMasqueSettingsScreen(
    registered: Boolean,
    transport: MasqueTransport,
    autoEnabled: Boolean,
    canClear: Boolean,
    active: Boolean,
    busy: Boolean,
    error: String?,
    onRegister: () -> Unit,
    onClear: () -> Unit,
    onTransport: (MasqueTransport) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    header: DesktopMasqueHeader = DesktopMasqueHeader(),
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    MasqueScreenContent(
        title = desktopString("warp_settings_title"),
        backLabel = desktopString("settings_back"),
        onBack = header.onBack,
        contentHeader = header.content,
        registered = registered,
        enabled = !busy && !active,
        busy = busy,
        canClear = canClear,
        error = error,
        transport = MasqueChoice.valueOf(transport.name),
        autoEnabled = autoEnabled,
        onRegister = onRegister,
        onClear = onClear,
        onTransport = { onTransport(MasqueTransport.valueOf(it.name)) },
        onAuto = onAutoEnabled,
        modifier = modifier,
        scrollState = scrollState,
        openTerms = ::openCloudflareTerms,
        labels = MasqueLabels(
            summary = desktopString("masque_summary"),
            registered = desktopString("masque_registered"),
            notRegistered = desktopString("masque_not_registered"),
            working = desktopString("masque_working"),
            register = desktopString("masque_register"),
            clear = desktopString("masque_clear"),
            clearWarning = desktopString("masque_clear_warning"),
            transport = desktopString("masque_transport"),
            auto = desktopString("masque_auto"),
            autoEnabled = desktopString("masque_auto_enabled"),
            consent = desktopString("masque_consent"),
            terms = desktopString("masque_terms"),
            accept = desktopString("masque_accept"),
            cancel = desktopString("masque_cancel"),
        ),
    )
}

private fun openCloudflareTerms() {
    runCatching {
        java.awt.Desktop.getDesktop().browse(java.net.URI("https://www.cloudflare.com/application/terms/"))
    }
}
