package ru.ozero.enginefptn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.commoncrypto.PreferenceAtRest
import java.util.concurrent.atomic.AtomicReference

class DataStoreFptnConfigStore(
    private val dataStore: DataStore<Preferences>,
) : FptnConfigStore {

    private class CachedConfig(val value: FptnConfig?, val needsFence: Boolean = false)

    private val cache = AtomicReference(CachedConfig(null))
    private val writes = Mutex()

    override fun config(): Flow<FptnConfig> = flow {
        dataStore.edit { migrateToken(it) }
        emitAll(dataStore.data.map { refreshCache() })
    }

    override fun currentConfig(): FptnConfig = cache.get().value ?: synchronized(this) {
        cache.get().value ?: runBlocking(Dispatchers.IO) {
            dataStore.edit { migrateToken(it) }
            refreshCache()
        }
    }

    override suspend fun update(transform: (FptnConfig) -> FptnConfig) {
        writes.withLock {
            var committed = false
            try {
                dataStore.edit { prefs ->
                    migrateToken(prefs)
                    val next = transform(readConfig(prefs))
                    writeConfig(prefs, next)
                }
                committed = true
                refreshCache()
            } catch (cancelled: CancellationException) {
                // The actor may still commit after the caller is cancelled.
                cache.set(CachedConfig(null, needsFence = true))
                throw cancelled
            } catch (failure: Throwable) {
                if (committed) cache.set(CachedConfig(null))
                throw failure
            }
        }
    }

    private suspend fun refreshCache(): FptnConfig {
        while (true) {
            val observed = cache.get()
            // Wait behind any unacknowledged write before allowing a fresh cache publication.
            if (observed.needsFence) dataStore.edit {}
            // A flow signal can be delayed. Read the current committed snapshot, not that older emission.
            val current = readConfig(dataStore.data.first())
            if (cache.compareAndSet(observed, CachedConfig(current))) return current
        }
    }

    private fun readConfig(prefs: Preferences): FptnConfig {
        val selectedServerName = prefs[KEY_SELECTED_SERVER]?.takeIf { it.isNotBlank() }
        return FptnConfig(
            token = readToken(prefs),
            selectedServerName = selectedServerName,
            bypassMethod = prefs[KEY_BYPASS_METHOD]?.takeIf { it.isNotBlank() }
                ?: FptnBypassMethod.DEFAULT.strategyName,
            sniDomain = prefs[KEY_SNI_DOMAIN]?.takeIf { it.isNotBlank() }
                ?: FptnConfig.DEFAULT_SNI_DOMAIN,
            autoSelect = prefs[KEY_AUTO_SELECT] != false || selectedServerName == null,
            reconnectOnNetworkChange = prefs[KEY_RECONNECT_NETWORK] != false,
            reconnectOnIpChange = prefs[KEY_RECONNECT_IP] == true,
            maxReconnectAttempts = prefs[KEY_MAX_ATTEMPTS] ?: 5,
            reconnectPauseSeconds = prefs[KEY_PAUSE_SECONDS] ?: 2,
            resetServerOnDisconnect = prefs[KEY_RESET_SERVER] != false,
        )
    }

    private fun writeConfig(prefs: MutablePreferences, cfg: FptnConfig) {
        if (cfg.token.isEmpty()) {
            prefs.remove(KEY_TOKEN)
            prefs.remove(KEY_TOKEN_ENC)
        } else {
            prefs[KEY_TOKEN_ENC] = PreferenceAtRest.seal(cfg.token)
            prefs.remove(KEY_TOKEN)
        }
        if (cfg.selectedServerName != null) {
            prefs[KEY_SELECTED_SERVER] = cfg.selectedServerName
        } else {
            prefs.remove(KEY_SELECTED_SERVER)
        }
        prefs[KEY_BYPASS_METHOD] = cfg.bypassMethod
        prefs[KEY_SNI_DOMAIN] = cfg.sniDomain
        prefs[KEY_AUTO_SELECT] = cfg.autoSelect
        prefs[KEY_RECONNECT_NETWORK] = cfg.reconnectOnNetworkChange
        prefs[KEY_RECONNECT_IP] = cfg.reconnectOnIpChange
        prefs[KEY_MAX_ATTEMPTS] = cfg.maxReconnectAttempts
        prefs[KEY_PAUSE_SECONDS] = cfg.reconnectPauseSeconds
        prefs[KEY_RESET_SERVER] = cfg.resetServerOnDisconnect
    }

    private fun readToken(prefs: Preferences): String {
        val sealed = prefs[KEY_TOKEN_ENC]
        if (!sealed.isNullOrEmpty()) return PreferenceAtRest.open(sealed)
        return prefs[KEY_TOKEN].orEmpty()
    }

    private fun migrateToken(prefs: MutablePreferences) {
        val plain = prefs[KEY_TOKEN] ?: return
        if (plain.isBlank()) {
            prefs.remove(KEY_TOKEN)
            return
        }
        val sealed = PreferenceAtRest.trySeal(plain) ?: return
        prefs[KEY_TOKEN_ENC] = sealed
        prefs.remove(KEY_TOKEN)
    }

    companion object {
        private val KEY_TOKEN = stringPreferencesKey("fptn_token")
        private val KEY_TOKEN_ENC = stringPreferencesKey("fptn_token_enc")
        private val KEY_SELECTED_SERVER = stringPreferencesKey("fptn_selected_server")
        private val KEY_BYPASS_METHOD = stringPreferencesKey("fptn_bypass_method")
        private val KEY_SNI_DOMAIN = stringPreferencesKey("fptn_sni_domain")
        private val KEY_AUTO_SELECT = booleanPreferencesKey("fptn_auto_select")
        private val KEY_RECONNECT_NETWORK = booleanPreferencesKey("fptn_reconnect_network")
        private val KEY_RECONNECT_IP = booleanPreferencesKey("fptn_reconnect_ip")
        private val KEY_MAX_ATTEMPTS = intPreferencesKey("fptn_max_attempts")
        private val KEY_PAUSE_SECONDS = intPreferencesKey("fptn_pause_seconds")
        private val KEY_RESET_SERVER = booleanPreferencesKey("fptn_reset_server")
    }
}
