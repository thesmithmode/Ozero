package ru.ozero.desktop

import java.awt.FileDialog
import java.awt.GraphicsEnvironment
import java.io.File
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPasswordField
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

class DesktopFileDialogsTest {
    @Test
    fun `native titles and password messages are available without fallback in every app language`() {
        val keys = listOf(
            "desktop_file_fptn", "desktop_file_singbox", "desktop_file_warp", "desktop_file_log",
            "desktop_file_export", "desktop_file_restore", "desktop_file_save_backup", "desktop_file_open_backup",
            "desktop_password_error", "desktop_password_create", "desktop_password_open", "desktop_password_repeat",
            "desktop_password_protect_title", "desktop_password_open_title", "desktop_password_length",
            "desktop_password_mismatch", "backup_cancel", "warp_rename_ok",
        )
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotBlank).forEach { tag ->
            keys.forEach { key ->
                val value = DesktopStrings.getExact(key, tag)
                assertEquals(value, DesktopStrings.get(key, tag))
                if (tag != "ru") assertFalse(value.any { it in 'А'..'я' }, "$tag $key")
            }
        }
    }

    @Test
    fun `file chooser titles use the selected language`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val titles = mutableListOf<String>()
        val files = DesktopFileDialogs("en") { titles += it.title }
        files.chooseFptnTokenFile()
        files.chooseSingboxProfileFile()
        files.chooseWarpProfileFile()
        files.chooseDesktopLogExportFile()
        files.chooseDesktopBackupFile(FileDialog.SAVE)
        files.chooseDesktopBackupFile(FileDialog.LOAD)
        files.chooseDesktopBackupFile(true)
        files.chooseDesktopBackupFile(false)
        assertEquals(
            listOf(
                "Import FPTN token", "Import sing-box profile", "Import WARP .conf", "Export Ozero log",
                "Export Ozero settings", "Restore Ozero settings", "Save Ozero backup", "Open Ozero backup",
            ),
            titles,
        )
    }

    @Test
    fun `password fields have localized accessible labels and are cleared before validation errors`() {
        for (confirm in listOf(true, false)) {
            var fields = emptyList<JPasswordField>()
            val errors = mutableListOf<String>()
            val result = requestDesktopBackupPassword(
                confirm, languageTag = "en",
                prompt = { panel, title ->
                    assertEquals(if (confirm) "Protect backup" else "Open backup", title)
                    fields = panel.components.filterIsInstance<JPasswordField>()
                    val labels = panel.components.filterIsInstance<JLabel>()
                    assertEquals(fields, labels.map { it.labelFor })
                    assertEquals(
                        if (confirm) "Password (at least 12 characters)" else "Backup password", labels[0].text,
                    )
                    if (confirm) assertEquals("Repeat password", labels[1].text)
                    fields.first().text = if (confirm) "p".repeat(12) else "short"
                    JOptionPane.OK_OPTION
                },
                reportError = {
                    assertTrue(fields.all { field -> field.password.isEmpty() })
                    errors += it
                },
            )
            assertNull(result)
            val expected = if (confirm) "Passwords do not match." else "Password must be 12 to 1024 characters long."
            assertEquals(listOf(expected), errors)
        }
    }

    @Test
    fun `file pickers preserve the selected directory and validate extensions ignoring case`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val folder = File(System.getProperty("java.io.tmpdir"))
        fun picker(mode: Int, defaultName: String?, vararg extensions: String) = DesktopFileDialogs { dialog ->
            assertEquals(mode, dialog.mode)
            assertEquals(defaultName, dialog.file)
            for (extension in extensions) {
                assertTrue(dialog.filenameFilter.accept(folder, "file.$extension"))
                assertFalse(dialog.filenameFilter.accept(folder, "file.$extension.tmp"))
            }
            dialog.directory = folder.path
            dialog.file = "chosen"
        }
        val selected = File(folder, "chosen")
        assertEquals(selected, picker(FileDialog.LOAD, null).chooseFptnTokenFile())
        assertEquals(selected, picker(FileDialog.LOAD, null, "JSON", "TXT").chooseSingboxProfileFile())
        assertEquals(selected, picker(FileDialog.LOAD, null, "CONF").chooseWarpProfileFile())
        assertEquals(selected, picker(FileDialog.SAVE, "ozero.log", "LOG").chooseDesktopLogExportFile())
        for (save in listOf(false, true)) {
            val mode = if (save) FileDialog.SAVE else FileDialog.LOAD
            val legacyName = if (save) "ozero-desktop.ozero-backup" else null
            val legacy = picker(mode, legacyName, "OZERO-BACKUP", "Properties")
            assertEquals(selected, legacy.chooseDesktopBackupFile(mode))
            assertEquals(selected, picker(mode, "ozero-backup.ozbk", "OZBK").chooseDesktopBackupFile(save))
        }
    }

    @Test
    fun `partial selections are cancelled and native peers released even on failure`() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        assertNull(DesktopFileDialogs { it.file = "orphan" }.chooseWarpProfileFile())
        assertNull(DesktopFileDialogs { it.directory = "." }.chooseFptnTokenFile())
        lateinit var dialog: FileDialog
        val picker = DesktopFileDialogs {
            dialog = it
            it.addNotify()
            error("show failed")
        }
        assertThrows(IllegalStateException::class.java) { picker.chooseDesktopBackupFile(true) }
        assertFalse(dialog.isDisplayable)
    }

    @Test
    fun `backup password bounds confirmation and cancellation clear all fields`() {
        fun submit(value: String, repeat: String?, cancel: Boolean = false, invalid: Boolean = false) {
            var fields = emptyList<JPasswordField>()
            val errors = mutableListOf<String>()
            val result = requestDesktopBackupPassword(
                confirm = repeat != null,
                prompt = { panel, _ ->
                    fields = panel.components.filterIsInstance<JPasswordField>()
                    assertEquals(if (repeat == null) 1 else 2, fields.size)
                    fields.first().text = value
                    if (repeat != null) fields.last().text = repeat
                    if (cancel) JOptionPane.CANCEL_OPTION else JOptionPane.OK_OPTION
                },
                reportError = { errors += it },
            )
            assertTrue(fields.all { it.password.isEmpty() })
            assertEquals(if (invalid) 1 else 0, errors.size)
            if (invalid || cancel) assertNull(result) else assertEquals(value, result?.concatToString())
        }
        val minimum = "p".repeat(12)
        submit(minimum, minimum)
        submit("p".repeat(1024), null)
        submit(minimum, null, cancel = true)
        submit(minimum, minimum, cancel = true)
        submit(minimum, "x".repeat(12), invalid = true)
        submit("p".repeat(11), null, invalid = true)
        submit("p".repeat(1025), null, invalid = true)
    }

    @Test
    fun `backup password reports bounds before confirmation mismatch`() {
        fun check(value: String, repeat: String, expected: String?) {
            val errors = mutableListOf<String>()
            val result = requestDesktopBackupPassword(
                confirm = true,
                languageTag = "ru",
                prompt = { panel, _ ->
                    val fields = panel.components.filterIsInstance<JPasswordField>()
                    fields.first().text = value
                    fields.last().text = repeat
                    JOptionPane.OK_OPTION
                },
                reportError = { errors += it },
            )
            assertEquals(listOfNotNull(expected), errors)
            if (expected == null) assertEquals(value, result?.concatToString()) else assertNull(result)
        }
        val bounds = "Пароль должен содержать от 12 до 1024 символов."
        check("abc", "abc", bounds)
        check("abc", "xyz", bounds)
        check("p".repeat(1025), "p".repeat(1025), bounds)
        check("p".repeat(12), "x".repeat(12), "Пароли не совпадают.")
        check("p".repeat(12), "p".repeat(12), null)
    }

    @Test
    fun `failed prompt clears both password fields before propagating the error`() {
        for (confirm in listOf(true, false)) {
            var fields = emptyList<JPasswordField>()
            assertThrows(IllegalStateException::class.java) {
                requestDesktopBackupPassword(confirm, prompt = { panel, _ ->
                    fields = panel.components.filterIsInstance<JPasswordField>()
                    fields.forEach { it.text = "temporary" }
                    error("prompt failed")
                })
            }
            assertTrue(fields.isNotEmpty() && fields.all { it.password.isEmpty() })
        }
    }
}
