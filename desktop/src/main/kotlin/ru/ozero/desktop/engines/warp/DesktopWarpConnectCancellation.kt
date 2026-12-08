package ru.ozero.desktop.engines.warp

internal fun cancelWarpConnectAttempt(
    cancelFirstConnect: () -> Boolean,
    cancelRegistration: () -> Boolean,
    cancelConnection: () -> Boolean,
    cancelPolicyRuntime: () -> Boolean,
): Boolean {
    val firstConnectCancelled = cancelFirstConnect()
    val registrationCancelled = cancelRegistration()
    val connectionCancelled = cancelConnection()
    val policyRuntimeCancelled = cancelPolicyRuntime()
    return firstConnectCancelled || registrationCancelled || connectionCancelled || policyRuntimeCancelled
}
