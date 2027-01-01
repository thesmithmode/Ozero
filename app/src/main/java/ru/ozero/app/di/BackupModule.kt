package ru.ozero.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import ru.ozero.app.ui.settings.LocaleApplier
import ru.ozero.app.ui.strategy.DomainListStore
import ru.ozero.app.ui.strategy.SavedStrategyStore
import ru.ozero.app.ui.strategy.StrategyTestSettingsStore
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.StrategyBackupProvider
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.auth.UrnetworkDeviceIdentity
import ru.ozero.enginewarp.WarpConfigSlotStore
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object BackupModule {

    @Provides
    @Singleton
    fun provideStrategyBackupProvider(
        settingsStore: StrategyTestSettingsStore,
        domainListStore: DomainListStore,
        savedStrategyStore: SavedStrategyStore,
    ): StrategyBackupProvider = StrategyBackupProviderImpl(
        settingsStore, domainListStore, savedStrategyStore,
    )

    @Provides
    @Singleton
    fun provideAppBackupManager(
        @ApplicationContext context: Context,
        ozeroSettings: DataStore<Preferences>,
        warpSlotStore: WarpConfigSlotStore,
        urnetworkStore: UrnetworkConfigStore,
        splitRuleDao: AppSplitRuleDao,
        fptnStore: FptnConfigStore,
        strategyProvider: StrategyBackupProvider,
        urnetworkDeviceIdentity: UrnetworkDeviceIdentity,
        masqueStore: MasqueProfileStore,
        autoStartGateway: AutoStartGateway,
        singboxProvider: SingboxBackupStore,
    ): AppBackupManager = AppBackupManager(
        ozeroSettings = ozeroSettings,
        warpSlotStore = warpSlotStore,
        urnetworkStore = urnetworkStore,
        splitRuleDao = splitRuleDao,
        fptnStore = fptnStore,
        strategyProvider = strategyProvider,
        urnetworkDeviceIdentity = urnetworkDeviceIdentity,
        masqueStore = masqueStore,
        autoStartGateway = autoStartGateway,
        singboxProvider = singboxProvider,
        onLocaleRestored = { tag ->
            LocaleApplier.restore(context, tag) { ozeroSettings.data.first()[SettingsKeys.UI_LOCALE_TAG] }
        },
    )
}
