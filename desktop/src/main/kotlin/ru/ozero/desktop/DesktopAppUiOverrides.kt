package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.compositionLocalOf
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport

/** Missing screen states are remembered by the app, independently of tab visibility. */
internal data class DesktopAppUiOverrides(
    val settingsScrollState: LazyListState? = null,
    val homeScrollState: ScrollState? = null,
    val singboxSettingsScrollState: LazyListState? = null,
    val fptnSettingsScrollState: ScrollState? = null,
    val warpSettingsScrollState: ScrollState? = null,
    val masqueSettingsScrollState: ScrollState? = null,
    val splitTunnelScrollState: ScrollState? = null,
    val operaSettingsScrollState: ScrollState? = null,
    val trafficStatsListState: LazyListState? = null,
    val navigationState: DesktopAppNavigationState? = null,
    val backupDialogLauncher: DesktopBackupDialogLauncher? = null,
    val backupRestoration: AtomicBoolean = AtomicBoolean(false),
    val flushDiagnostics: AtomicReference<(() -> Boolean)?> = AtomicReference(null),
    // The installed application opts into network refresh; isolated UI hosts do not.
    val autoUpdateRuleSets: Boolean = false,
    val seedBundledSubscriptions: Boolean = false,
    val chooseSingboxProfileFile: (String?) -> File? = { DesktopFileDialogs(it).chooseSingboxProfileFile() },
    val chooseWarpProfileFile: (String?) -> File? = { DesktopFileDialogs(it).chooseWarpProfileFile() },
    val initialOnboarding: Boolean = false,
    val singboxServerProbe: ru.ozero.desktop.engines.singbox.DesktopSingboxServerProbe =
        ru.ozero.desktop.engines.singbox.DesktopSingboxServerProbe(),
    val byeDpiStrategyScan: ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan =
        ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan(),
    val warpRuntimeSupport: DesktopWarpRuntimeSupport? = null,
    val windowsServiceHelp: WindowsServiceHelpOverrides? = null,
    val chooseFptnTokenFile: (String?) -> File? = { DesktopFileDialogs(it).chooseFptnTokenFile() },
    val chooseLogExportFile: (String?) -> File? = { DesktopFileDialogs(it).chooseDesktopLogExportFile() },
    val copyText: (String) -> Unit = { text ->
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    },
)

internal val LocalDesktopAppUiOverrides = compositionLocalOf { DesktopAppUiOverrides() }
