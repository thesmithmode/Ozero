package ru.ozero.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GridLayout
import java.io.File
import java.io.FilenameFilter
import java.util.Arrays
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

private val systemFiles = DesktopFileDialogs { it.isVisible = true }

/** Disk reads must not occupy the Swing thread, and cancellation must never become an import error. */
internal suspend fun <T> readDesktopProfileFile(file: File, read: (File) -> T): Result<T> = try {
    Result.success(runInterruptible(Dispatchers.IO) { read(file) })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal fun chooseFptnTokenFile(): File? = systemFiles.chooseFptnTokenFile()

internal fun chooseSingboxProfileFile(): File? = systemFiles.chooseSingboxProfileFile()

internal fun chooseDesktopBackupFile(mode: Int): File? = systemFiles.chooseDesktopBackupFile(mode)

internal fun chooseDesktopLogExportFile(): File? = systemFiles.chooseDesktopLogExportFile()

internal fun chooseWarpProfileFile(): File? = systemFiles.chooseWarpProfileFile()

internal fun chooseDesktopBackupFile(save: Boolean): File? = systemFiles.chooseDesktopBackupFile(save)

internal class DesktopFileDialogs(private val show: (FileDialog) -> Unit) {
    private fun select(dialog: FileDialog): File? {
        try {
            show(dialog)
            val directory = dialog.directory ?: return null
            val name = dialog.file ?: return null
            return File(directory, name)
        } finally {
            dialog.dispose()
        }
    }

    fun chooseFptnTokenFile(): File? {
        val dialog = FileDialog(null as Frame?, "Импорт токена FPTN", FileDialog.LOAD)
        return select(dialog)
    }

    fun chooseSingboxProfileFile(): File? {
        val dialog = FileDialog(null as Frame?, "Импорт профиля sing-box", FileDialog.LOAD).apply {
            filenameFilter = FilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
        }
        return select(dialog)
    }

    fun chooseDesktopBackupFile(mode: Int): File? {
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
        return select(dialog)
    }

    fun chooseDesktopLogExportFile(): File? {
        val dialog = FileDialog(null as Frame?, "Экспорт журнала Ozero", FileDialog.SAVE).apply {
            file = "ozero.log"
            filenameFilter = FilenameFilter { _, name -> name.endsWith(".log", ignoreCase = true) }
        }
        return select(dialog)
    }

    fun chooseWarpProfileFile(): File? {
        val dialog = FileDialog(null as Frame?, "Импорт WARP .conf", FileDialog.LOAD).apply {
            filenameFilter = FilenameFilter { _, name -> name.endsWith(".conf", ignoreCase = true) }
        }
        return select(dialog)
    }

    fun chooseDesktopBackupFile(save: Boolean): File? {
        val dialog = FileDialog(
            null as Frame?,
            if (save) "Сохранить резервную копию Ozero" else "Открыть резервную копию Ozero",
            if (save) FileDialog.SAVE else FileDialog.LOAD,
        ).apply {
            file = "ozero-backup.ozbk"
            filenameFilter = FilenameFilter { _, name ->
                name.endsWith(".ozbk", ignoreCase = true) || !save && name.endsWith(".ozb", ignoreCase = true)
            }
        }
        return select(dialog)
    }
}

internal interface DesktopBackupDialogLauncher {
    fun chooseBackupFile(save: Boolean): File?
    fun requestPassword(confirm: Boolean): CharArray?

    fun confirmImportWarning(
        title: String,
        message: String,
        continueLabel: String,
        cancelLabel: String,
    ): Boolean = false
}

internal object SystemDesktopBackupDialogLauncher : DesktopBackupDialogLauncher {
    override fun chooseBackupFile(save: Boolean): File? = chooseDesktopBackupFile(save)

    override fun requestPassword(confirm: Boolean): CharArray? = requestDesktopBackupPassword(confirm)

    override fun confirmImportWarning(
        title: String,
        message: String,
        continueLabel: String,
        cancelLabel: String,
    ): Boolean {
        val warningText = JTextArea(message, 8, 52).apply {
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
        }
        val content = JPanel(BorderLayout()).apply {
            add(JScrollPane(warningText).apply { preferredSize = Dimension(480, 180) }, BorderLayout.CENTER)
        }
        val options = arrayOf(continueLabel, cancelLabel)
        return JOptionPane.showOptionDialog(
            null,
            content,
            title,
            JOptionPane.DEFAULT_OPTION,
            JOptionPane.WARNING_MESSAGE,
            null,
            options,
            cancelLabel,
        ) == 0
    }
}

internal fun requestDesktopBackupPassword(
    confirm: Boolean,
    prompt: (JPanel, String) -> Int = { panel, title ->
        JOptionPane.showConfirmDialog(null, panel, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
    },
    reportError: (String) -> Unit = { message ->
        JOptionPane.showMessageDialog(null, message, "Не удалось проверить пароль", JOptionPane.ERROR_MESSAGE)
    },
): CharArray? {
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
    val choice = try {
        prompt(panel, if (confirm) "Защитить резервную копию" else "Открыть резервную копию")
    } catch (failure: Throwable) {
        passwordField.text = ""
        confirmationField?.text = ""
        throw failure
    }
    val password = passwordField.password
    val confirmation = confirmationField?.password
    passwordField.text = ""
    confirmationField?.text = ""
    if (choice != JOptionPane.OK_OPTION) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        return null
    }
    val error = when {
        password.size !in 12..1024 -> "Пароль должен содержать от 12 до 1024 символов."
        confirmation != null && !password.contentEquals(confirmation) -> "Пароли не совпадают."
        else -> null
    }
    if (error != null) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        reportError(error)
        return null
    }
    confirmation?.let { Arrays.fill(it, '\u0000') }
    return password
}
