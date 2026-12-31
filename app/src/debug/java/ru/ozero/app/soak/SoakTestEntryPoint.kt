package ru.ozero.app.soak

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.enginemasque.MasqueRuntime
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SoakTestEntryPoint {
    fun engines(): Set<@JvmSuppressWildcards EnginePlugin>
    fun settingsRepository(): SettingsRepository
    fun masqueProfileStore(): MasqueProfileStore
    fun masqueRuntime(): MasqueRuntime

    @SingboxPrefs
    fun singboxDataStore(): DataStore<Preferences>

    fun subscriptionGroupDao(): SubscriptionGroupDao
    fun proxyProfileDao(): ProxyProfileDao
    fun tunnelController(): TunnelController
}
