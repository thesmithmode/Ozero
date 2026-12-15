package ru.ozero.desktop.settings

/** Stored for settings compatibility; the desktop UI is always dark like Android (OzeroTheme(darkTheme = true)). */
enum class DesktopColorMode(val title: String, val description: String) {
    SYSTEM("Системная", "Следовать оформлению Windows или Linux."),
    LIGHT("Светлая", "Всегда использовать светлое оформление."),
    DARK("Тёмная", "Всегда использовать тёмное оформление."),
}
