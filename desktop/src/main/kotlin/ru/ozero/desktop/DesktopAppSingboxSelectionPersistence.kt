package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore

/** The local profile and its selection are one durable generation. Cached-to-cached
 * selections write only the single atomic preferences destination. */
internal fun persistDesktopSingboxSelection(
    store: DesktopSingboxProfileStore,
    preferences: DesktopPreferencesStore,
    localProfile: SingboxDesktopProfile?,
    savePreferences: () -> Unit,
) {
    val previous = store.snapshot()
    val next = localProfile?.sourceJson?.toByteArray(Charsets.UTF_8)
    try {
        if (store.snapshotMatches(previous, next)) {
            savePreferences()
        } else {
            DesktopBackupStoreTransaction.runDurable {
                replace(DesktopBackupStoreKey.SINGBOX, { previous }, store::restore) { store.restore(next) }
                replace(
                    DesktopBackupStoreKey.PREFERENCES, preferences::snapshot, preferences::restoreSnapshot,
                    savePreferences,
                )
            }
        }
    } finally {
        previous?.fill(0)
        next?.fill(0)
    }
}
