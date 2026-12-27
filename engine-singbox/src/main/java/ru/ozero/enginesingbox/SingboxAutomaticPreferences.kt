package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey

val SINGBOX_PINNED_PROFILE_KEY = longPreferencesKey("singbox_pinned_profile_id")
val SINGBOX_AUTO_GROUP_KEY = longPreferencesKey("singbox_auto_group_id")
fun singboxExcludedCountriesKey(groupId: Long): Preferences.Key<Set<String>> =
    stringSetPreferencesKey("singbox_auto_excluded_countries_$groupId")
