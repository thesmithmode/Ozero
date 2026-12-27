package ru.ozero.desktop.settings

internal data class UrnetworkDesktopLocationQuery(
    val value: String = "",
    val onChange: (String) -> Unit = {},
)
