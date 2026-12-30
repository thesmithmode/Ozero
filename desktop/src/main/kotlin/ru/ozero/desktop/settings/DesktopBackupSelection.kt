package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.corebackup.DesktopBackupFormat
import ru.ozero.desktop.engines.masque.MasqueTransport

internal fun selectBackupData(data: DesktopBackupData): DesktopBackupData {
    require(data.categories.isNotEmpty())
    val core = BackupCategory.CORE in data.categories
    val masque = BackupCategory.MASQUE in data.categories
    return data.copy(
        preferences = if (core) data.preferences else DesktopUserPreferences(),
        gfVpnSettings = if (BackupCategory.GFVPN in data.categories) data.gfVpnSettings else null,
        routingConfig = if (core) data.routingConfig else null,
        warpProfiles = if (core) data.warpProfiles else emptyList(),
        singboxProfileJson = if (core) data.singboxProfileJson else null,
        localSingboxProfileJson = if (core) data.localSingboxProfileJson else null,
        subscriptionGroups = if (core) data.subscriptionGroups else emptyList(),
        fptnToken = if (core) data.fptnToken else null,
        masqueProfileJson = if (masque) data.masqueProfileJson else null,
        masqueTransport = if (masque) data.masqueTransport else MasqueTransport.AUTO.name,
        byeDpiSettings = if (BackupCategory.BYEDPI in data.categories) data.byeDpiSettings else DesktopByeDpiSettings(),
    )
}

internal fun decodeBackupCategories(root: JSONObject, partial: Boolean, supportsGfVpn: Boolean): Set<BackupCategory> {
    return DesktopBackupFormat.categories(root, partial, supportsGfVpn).mapTo(mutableSetOf(), BackupCategory::valueOf)
}
