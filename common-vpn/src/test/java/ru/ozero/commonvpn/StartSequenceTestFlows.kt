package ru.ozero.commonvpn

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import ru.ozero.enginescore.settings.SettingsModel

internal fun stalledStartupSettings(): Flow<SettingsModel> = flow {
    awaitCancellation()
}
