package ru.ozero.desktop

internal data class DesktopSettingsAppearance(
    /** Stored UI language preference; null follows the system language like Android. */
    val languageTag: String? = null,
)
