package ru.ozero.desktop.settings

internal fun persistDesktopWarpProfiles(
    profiles: List<DesktopWarpProfileSlot>,
    persist: (List<DesktopWarpProfileSlot>) -> Unit,
    commit: (List<DesktopWarpProfileSlot>) -> Unit,
    afterPersist: () -> Unit = {},
    onFailure: (Exception) -> Unit,
): Boolean {
    try {
        persist(profiles)
    } catch (failure: Exception) {
        onFailure(failure)
        return false
    }
    commit(profiles)
    afterPersist()
    return true
}
