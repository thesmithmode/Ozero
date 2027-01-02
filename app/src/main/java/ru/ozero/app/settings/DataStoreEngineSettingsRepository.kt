package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.EngineSettingsRepository
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.OperaServerAddress
import ru.ozero.enginescore.settings.SettingsKeys

internal class DataStoreEngineSettingsRepository(
    private val dataStore: DataStore<Preferences>,
) : EngineSettingsRepository {
    override suspend fun setOperaAutoEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            val priority = prefs.readEngineAutoPriority()
            val next = if (enabled) {
                (priority + EngineId.OPERA).distinct()
            } else {
                priority.filterNot { it == EngineId.OPERA }
            }
            prefs[SettingsKeys.OPERA_AUTO_ENABLED] = enabled
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = next.joinToString(",") { it.name }
        }
    }

    override suspend fun setOperaRegion(region: String) {
        require(region in setOf("EU", "AS", "AM"))
        dataStore.edit { prefs ->
            if (prefs[SettingsKeys.OPERA_REGION] != region) prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
            prefs[SettingsKeys.OPERA_REGION] = region
        }
    }

    override suspend fun setOperaSelection(selection: String) {
        require(selection in setOf("first", "random", "fastest"))
        dataStore.edit { prefs ->
            prefs[SettingsKeys.OPERA_SELECTION] = selection
            prefs.remove(SettingsKeys.OPERA_SERVER_ADDRESS)
        }
    }

    override suspend fun setOperaServerAddress(address: String?) {
        dataStore.edit { it.writeOperaAddress(address) }
    }

    override suspend fun setOperaServerAddressForRegion(expectedRegion: String, address: String?): Boolean {
        var accepted = false
        dataStore.updateData { prefs ->
            accepted = prefs.readOperaRegion() == expectedRegion
            if (accepted) prefs.toMutablePreferences().apply { writeOperaAddress(address) } else prefs
        }
        return accepted
    }

    private fun MutablePreferences.writeOperaAddress(address: String?) {
        if (address == null) {
            remove(SettingsKeys.OPERA_SERVER_ADDRESS)
        } else {
            require(OperaServerAddress.isValid(address))
            this[SettingsKeys.OPERA_SERVER_ADDRESS] = address
        }
    }

    override suspend fun updateGfVpnOptions(transform: (GfVpnOptions) -> GfVpnOptions) {
        dataStore.edit { prefs ->
            val current = GfVpnOptions.decode(prefs[SettingsKeys.GFVPN_OPTIONS])
            prefs[SettingsKeys.GFVPN_OPTIONS] = transform(current).encode()
        }
    }

    override suspend fun setWarpTransport(engine: EngineId) {
        require(engine == EngineId.WARP || engine == EngineId.MASQUE)
        dataStore.edit { it[SettingsKeys.WARP_TRANSPORT] = engine.name }
    }

    override suspend fun setManualEngine(engine: EngineId?) {
        dataStore.edit { prefs ->
            if (prefs[SettingsKeys.WARP_TRANSPORT] == null) {
                prefs[SettingsKeys.WARP_TRANSPORT] =
                    if (prefs.readManualEngine() == EngineId.MASQUE || engine == EngineId.MASQUE) {
                        EngineId.MASQUE.name
                    } else {
                        EngineId.WARP.name
                    }
            }
            if (engine == null) {
                prefs.remove(SettingsKeys.MANUAL_ENGINE)
            } else {
                prefs[SettingsKeys.MANUAL_ENGINE] = engine.name
            }
        }
    }

    override suspend fun setSingboxUseByeDpiUpstream(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] = enabled }
    }

    override suspend fun setEngineAutoPriority(priority: List<EngineId>) {
        dataStore.edit { it.writeEngineAutoPriority(priority) }
    }

    override suspend fun setEngineAutoPriorityIfCurrent(expected: List<EngineId>, priority: List<EngineId>): Boolean {
        var accepted = false
        dataStore.updateData { prefs ->
            accepted = prefs.readEngineAutoPriority() == expected
            if (accepted) prefs.toMutablePreferences().apply { writeEngineAutoPriority(priority) } else prefs
        }
        return accepted
    }

    private fun MutablePreferences.writeEngineAutoPriority(priority: List<EngineId>) {
        val operaEnabled = this[SettingsKeys.OPERA_AUTO_ENABLED] == true
        val cleaned = priority.distinct().filter {
            !it.isStub && (it != EngineId.OPERA || operaEnabled)
        }
        if (cleaned.isEmpty()) {
            remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
        } else {
            this[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned.joinToString(",") { it.name }
        }
    }

    override suspend fun setUrnetworkEnabled(enabled: Boolean) {
        dataStore.edit { it[SettingsKeys.URNETWORK_ENABLED] = enabled }
    }

    override suspend fun setUrnetworkJwt(jwt: String?) {
        dataStore.edit { prefs ->
            if (jwt == null) {
                prefs.remove(SettingsKeys.URNETWORK_JWT)
            } else {
                prefs[SettingsKeys.URNETWORK_JWT] = jwt
            }
        }
    }

    override suspend fun setUrnetworkCountryCode(code: String?) {
        dataStore.edit { prefs -> prefs.writeUrnetworkCountryCode(code) }
    }

    override suspend fun setUrnetworkCountryCodeIfCurrent(code: String, isCurrent: () -> Boolean) {
        dataStore.edit { prefs ->
            if (isCurrent()) prefs.writeUrnetworkCountryCode(code)
        }
    }

    private fun MutablePreferences.writeUrnetworkCountryCode(code: String?) {
        val cleaned = code?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
        if (cleaned == null) {
            remove(SettingsKeys.URNETWORK_COUNTRY_CODE)
        } else {
            this[SettingsKeys.URNETWORK_COUNTRY_CODE] = cleaned
        }
    }
}
