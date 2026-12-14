package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GridLayout
import java.io.File
import java.io.FilenameFilter
import java.util.Arrays
import javax.swing.JPasswordField
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel

internal fun chooseFptnTokenFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт токена FPTN", FileDialog.LOAD)
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

internal fun chooseSingboxProfileFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт профиля sing-box", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

internal fun chooseDesktopBackupFile(mode: Int): File? {
    val isExport = mode == FileDialog.SAVE
    val dialog = FileDialog(
        null as Frame?,
        if (isExport) "Экспорт настроек Ozero" else "Восстановление настроек Ozero",
        mode,
    ).apply {
        filenameFilter = FilenameFilter { _, name ->
            name.endsWith(".ozero-backup", ignoreCase = true) ||
                name.endsWith(".properties", ignoreCase = true)
        }
        if (isExport) file = "ozero-desktop.ozero-backup"
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

internal fun chooseDesktopLogExportFile(): File? {
    val dialog = FileDialog(null as Frame?, "Экспорт журнала Ozero", FileDialog.SAVE).apply {
        file = "ozero.log"
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".log", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

internal fun chooseWarpProfileFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт WARP .conf", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".conf", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

internal interface DesktopBackupDialogLauncher {
    fun chooseBackupFile(save: Boolean): File?
    fun requestPassword(confirm: Boolean): CharArray?
}

internal object SystemDesktopBackupDialogLauncher : DesktopBackupDialogLauncher {
    override fun chooseBackupFile(save: Boolean): File? = chooseDesktopBackupFile(save)

    override fun requestPassword(confirm: Boolean): CharArray? = requestDesktopBackupPassword(confirm)
}

internal fun chooseDesktopBackupFile(save: Boolean): File? {
    val dialog = FileDialog(
        null as Frame?,
        if (save) "Сохранить резервную копию Ozero" else "Открыть резервную копию Ozero",
        if (save) FileDialog.SAVE else FileDialog.LOAD,
    ).apply {
        file = "ozero-backup.ozbk"
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".ozbk", ignoreCase = true) }
    }
    dialog.isVisible = true
    val directory = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(directory, name)
}

internal fun requestDesktopBackupPassword(confirm: Boolean): CharArray? {
    val passwordField = JPasswordField(24)
    val confirmationField = if (confirm) JPasswordField(24) else null
    val panel = JPanel(GridLayout(if (confirm) 4 else 2, 1, 0, 4)).apply {
        add(JLabel(if (confirm) "Пароль (не менее 12 символов)" else "Пароль резервной копии"))
        add(passwordField)
        if (confirmationField != null) {
            add(JLabel("Повторите пароль"))
            add(confirmationField)
        }
    }
    val choice = JOptionPane.showConfirmDialog(
        null,
        panel,
        if (confirm) "Защитить резервную копию" else "Открыть резервную копию",
        JOptionPane.OK_CANCEL_OPTION,
        JOptionPane.PLAIN_MESSAGE,
    )
    val password = passwordField.password
    val confirmation = confirmationField?.password
    passwordField.text = ""
    confirmationField?.text = ""
    if (choice != JOptionPane.OK_OPTION) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        return null
    }
    if (password.size !in 12..1024 || (confirmation != null && !password.contentEquals(confirmation))) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        JOptionPane.showMessageDialog(
            null,
            if (confirmation == null) "Пароль должен содержать от 12 до 1024 символов." else "Пароли не совпадают.",
            "Не удалось проверить пароль",
            JOptionPane.ERROR_MESSAGE,
        )
        return null
    }
    confirmation?.let { Arrays.fill(it, '\u0000') }
    return password
}
