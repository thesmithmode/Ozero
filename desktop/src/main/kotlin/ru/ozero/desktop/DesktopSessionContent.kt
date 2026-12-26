package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier

// A null label retains the platform's own verification contract.
internal val LocalDesktopSessionStatus = compositionLocalOf<String?> { null }
internal val LocalDesktopHomeAccess = compositionLocalOf { DesktopHomeAccess.Standard }

@Composable
internal fun DesktopSessionContent(
    access: DesktopHomeAccess,
    checkPolicy: Boolean,
    content: @Composable () -> Unit,
) {
    val status = when {
        access == DesktopHomeAccess.Local -> "Локальный режим · без внешнего VPN"
        !checkPolicy -> null
        access == DesktopHomeAccess.Confirmed -> "Интернет проверен при запуске"
        access == DesktopHomeAccess.Failed -> "Ошибка соединения"
        access == DesktopHomeAccess.Recovering -> "Восстановление: проверка сети…"
        access == DesktopHomeAccess.Checking -> "Проверка подключения…"
        else -> "Доступ в интернет не подтверждён"
    }
    CompositionLocalProvider(
        LocalDesktopSessionStatus provides status,
        LocalDesktopHomeAccess provides access,
    ) {
        Box(modifier = Modifier.fillMaxSize()) { content() }
    }
}
