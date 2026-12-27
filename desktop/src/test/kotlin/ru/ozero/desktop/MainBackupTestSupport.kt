package ru.ozero.desktop

import java.io.File
import java.nio.file.Path

internal const val MAIN_BACKUP_RESTORED = "Резервная копия восстановлена."
internal const val MAIN_BACKUP_PASSWORD = "local-backup-password"

internal class MainBackupTestDialogs(
    var path: Path?,
    var providePassword: Boolean = true,
) : DesktopBackupDialogLauncher {
    val operations = mutableListOf<String>()
    val passwords = mutableListOf<CharArray>()

    override fun chooseBackupFile(save: Boolean): File? {
        operations += if (save) "save" else "open"
        return path?.toFile()
    }

    override fun requestPassword(confirm: Boolean): CharArray? {
        operations += if (confirm) "confirm" else "unlock"
        return if (providePassword) MAIN_BACKUP_PASSWORD.toCharArray().also(passwords::add) else null
    }
}
