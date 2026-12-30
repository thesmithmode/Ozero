package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.SINGBOX_UNAVAILABLE_PIN
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile

internal suspend fun reconcileSubscriptionSelection(dataStore: DataStore<Preferences>, profileDao: ProxyProfileDao) {
    withSingboxStorageCoordination {
        dataStore.edit { prefs ->
            val selected = prefs[SingboxProbeService.SELECTED_PROFILE_KEY] ?: return@edit
            if (selected == SingboxEngine.SELECTED_AUTO) return@edit
            val current = profileDao.getById(selected)
            if (prefs[SINGBOX_PINNED_PROFILE_KEY] == selected) {
                prefs.reconcilePin(profileDao, current)
            } else if (current == null) {
                prefs.remove(SingboxProbeService.SELECTED_PROFILE_KEY)
                prefs.remove(SingboxProbeService.BEAN_KEY)
            }
        }
    }
}

private suspend fun MutablePreferences.reconcilePin(profileDao: ProxyProfileDao, current: ProxyProfile?) {
    // The pre-refresh callback also upgrades pins saved before identities were introduced.
    val expected = this[SINGBOX_PIN_IDENTITY_KEY] ?: current?.singboxPinIdentity()?.also {
        this[SINGBOX_PIN_IDENTITY_KEY] = it
    }
    val match = when {
        expected == null -> current
        current?.singboxPinIdentity() == expected -> current
        else -> expected.substringBefore(':').toLongOrNull()?.let { groupId ->
            profileDao.getByGroupId(groupId).singleOrNull { it.singboxPinIdentity() == expected }
        }
    }
    if (match != null) {
        this[SINGBOX_PINNED_PROFILE_KEY] = match.id
        this[SingboxProbeService.SELECTED_PROFILE_KEY] = match.id
        this[SingboxProbeService.BEAN_KEY] = match.beanBlob
    } else {
        if (current != null) {
            this[SINGBOX_PINNED_PROFILE_KEY] = SINGBOX_UNAVAILABLE_PIN
            this[SingboxProbeService.SELECTED_PROFILE_KEY] = SINGBOX_UNAVAILABLE_PIN
        }
        remove(SingboxProbeService.BEAN_KEY)
    }
}
