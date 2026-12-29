package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject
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
    if (!partial) {
        return buildSet {
            add(BackupCategory.CORE)
            if (root.has("masqueProfile")) add(BackupCategory.MASQUE)
            if (root.has("byeDpiSettings")) add(BackupCategory.BYEDPI)
        }
    }
    val names = root.optJSONArray("categories") ?: throw IOException("Backup categories are invalid")
    val categoryNames = (0 until names.length()).map { names.opt(it) }
    val invalidCount = categoryNames.size !in 1..BackupCategory.entries.size + 1
    val invalidTypes = categoryNames.any { it !is String }
    val duplicateNames = categoryNames.distinct().size != categoryNames.size
    val unknownNames = categoryNames.any { name ->
        (name == BackupCategory.GFVPN.name && !supportsGfVpn) ||
            (name != "MASTER_DNS" && BackupCategory.entries.none { it.name == name })
    }
    val invalidShape = invalidCount || invalidTypes || duplicateNames
    if (invalidShape || unknownNames) throw IOException("Backup categories are invalid")
    return categoryNames.mapNotNull { name -> BackupCategory.entries.firstOrNull { it.name == name } }.toSet()
        .also { if (it.isEmpty()) throw IOException("Backup categories are invalid") }
}
