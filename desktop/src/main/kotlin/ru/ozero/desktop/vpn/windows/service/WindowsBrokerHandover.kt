package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.windows.WindowsNativeVpnHandover

internal interface WindowsBrokerHandover {
    fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T
}

internal object WindowsSystemBrokerHandover : WindowsBrokerHandover {
    override fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T =
        WindowsNativeVpnHandover.withHandover(consent, onStage, start)
}

internal fun <T> withNativeHandover(
    enabled: Boolean,
    handover: WindowsBrokerHandover,
    consent: Boolean,
    egressOnly: Boolean,
    onStage: (String) -> Unit = {},
    start: () -> T,
): T = if (enabled && !egressOnly) {
    handover.run(consent, onStage, start)
} else {
    start()
}
