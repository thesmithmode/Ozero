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
import ru.ozero.desktop.settings.DesktopStrings

/** Disk reads must not occupy the Swing thread, and cancellation must never become an import error. */
internal suspend fun <T> readDesktopProfileFile(file: File, read: (File) -> T): Result<T> = try {
    Result.success(runInterruptible(Dispatchers.IO) { read(file) })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal class DesktopFileDialogs(
    languageTag: String? = null,
    private val show: (FileDialog) -> Unit = { it.isVisible = true },
) {
    private val tag = DesktopStrings.resolveTag(languageTag)

    private fun title(key: String) = DesktopStrings.get(key, tag)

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
        val dialog = FileDialog(null as Frame?, title("desktop_file_fptn"), FileDialog.LOAD)
        return select(dialog)
    }

    fun chooseSingboxProfileFile(): File? {
        val dialog = FileDialog(null as Frame?, title("desktop_file_singbox"), FileDialog.LOAD).apply {
            filenameFilter = FilenameFilter { _, name ->
                name.endsWith(".json", ignoreCase = true) ||
                    name.endsWith(".txt", ignoreCase = true)
            }
        }
        return select(dialog)
    }

    fun chooseDesktopBackupFile(mode: Int): File? {
        val isExport = mode == FileDialog.SAVE
        val dialog = FileDialog(
            null as Frame?,
            title(if (isExport) "desktop_file_export" else "desktop_file_restore"),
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
        val dialog = FileDialog(null as Frame?, title("desktop_file_log"), FileDialog.SAVE).apply {
            file = "ozero.log"
            filenameFilter = FilenameFilter { _, name -> name.endsWith(".log", ignoreCase = true) }
        }
        return select(dialog)
    }

    fun chooseWarpProfileFile(): File? {
        val dialog = FileDialog(null as Frame?, title("desktop_file_warp"), FileDialog.LOAD).apply {
            filenameFilter = FilenameFilter { _, name -> name.endsWith(".conf", ignoreCase = true) }
        }
        return select(dialog)
    }

    fun chooseDesktopBackupFile(save: Boolean): File? {
        val dialog = FileDialog(
            null as Frame?,
            title(if (save) "desktop_file_save_backup" else "desktop_file_open_backup"),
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

internal class SystemDesktopBackupDialogLauncher(private val language: () -> String?) : DesktopBackupDialogLauncher {
    override fun chooseBackupFile(save: Boolean): File? = DesktopFileDialogs(language()).chooseDesktopBackupFile(save)

    override fun requestPassword(confirm: Boolean): CharArray? = requestDesktopBackupPassword(confirm, language())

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

private fun passwordDialog(content: Any, title: String, tag: String, error: Boolean): Int {
    val ok = DesktopStrings.get("warp_rename_ok", tag)
    val options = if (error) arrayOf(ok) else arrayOf(ok, DesktopStrings.get("backup_cancel", tag))
    return JOptionPane.showOptionDialog(
        null, content, title,
        if (error) JOptionPane.DEFAULT_OPTION else JOptionPane.OK_CANCEL_OPTION,
        if (error) JOptionPane.ERROR_MESSAGE else JOptionPane.PLAIN_MESSAGE,
        null, options, ok,
    )
}

private fun passwordError(password: CharArray, confirmation: CharArray?): String? = when {
    password.size !in 12..1024 -> "desktop_password_length"
    confirmation != null && !password.contentEquals(confirmation) -> "desktop_password_mismatch"
    else -> null
}

internal fun requestDesktopBackupPassword(
    confirm: Boolean,
    languageTag: String? = null,
    prompt: ((JPanel, String) -> Int)? = null,
    reportError: ((String) -> Unit)? = null,
): CharArray? {
    val tag = DesktopStrings.resolveTag(languageTag)
    fun text(key: String) = DesktopStrings.get(key, tag)
    val passwordField = JPasswordField(24)
    val confirmationField = if (confirm) JPasswordField(24) else null
    val panel = JPanel(GridLayout(if (confirm) 4 else 2, 1, 0, 4)).apply {
        val label = text(if (confirm) "desktop_password_create" else "desktop_password_open")
        add(JLabel(label).apply { labelFor = passwordField })
        add(passwordField)
        if (confirmationField != null) {
            add(JLabel(text("desktop_password_repeat")).apply { labelFor = confirmationField })
            add(confirmationField)
        }
    }
    val choice = try {
        val title = text(if (confirm) "desktop_password_protect_title" else "desktop_password_open_title")
        prompt?.invoke(panel, title) ?: passwordDialog(panel, title, tag, error = false)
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
    val error = passwordError(password, confirmation)
    if (error != null) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        val message = text(error)
        if (reportError != null) {
            reportError(message)
        } else {
            passwordDialog(message, text("desktop_password_error"), tag, error = true)
        }
        return null
    }
    confirmation?.let { Arrays.fill(it, '\u0000') }
    return password
}
