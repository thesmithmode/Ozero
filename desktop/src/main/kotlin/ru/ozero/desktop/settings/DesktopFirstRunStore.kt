package ru.ozero.desktop.settings

import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences

/** Persists whether the local desktop user completed first-run setup. */
internal class DesktopFirstRunStore(
    private val preferences: Preferences = Preferences.userRoot().node(PREFERENCES_NODE),
) {
    fun isComplete(): Boolean = preferences.getBoolean(FIRST_RUN_COMPLETE_KEY, false)

    @Throws(BackingStoreException::class)
    fun markComplete() {
        preferences.putBoolean(FIRST_RUN_COMPLETE_KEY, true)
        preferences.flush()
    }

    private companion object {
        const val PREFERENCES_NODE = "ru/ozero/desktop"
        const val FIRST_RUN_COMPLETE_KEY = "first_run_complete"
    }
}
