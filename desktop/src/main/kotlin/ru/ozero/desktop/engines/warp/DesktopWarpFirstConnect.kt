package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.settings.DesktopWarpProfileSlot

internal class DesktopWarpFirstConnect(
    private val autoConfig: DesktopWarpAutoConfig,
) {
    suspend fun resolve(
        selectedProfile: () -> DesktopWarpProfileSlot?,
        saveProfile: suspend (DesktopWarpProfile) -> DesktopWarpProfileSlot,
        onProgress: ((String) -> Unit)? = null,
    ): DesktopWarpProfileSlot = selectedProfile() ?: register(saveProfile, onProgress)

    suspend fun register(
        saveProfile: suspend (DesktopWarpProfile) -> DesktopWarpProfileSlot,
        onProgress: ((String) -> Unit)? = null,
    ): DesktopWarpProfileSlot = saveProfile(autoConfig.register(onProgress).getOrThrow().profile)
}
