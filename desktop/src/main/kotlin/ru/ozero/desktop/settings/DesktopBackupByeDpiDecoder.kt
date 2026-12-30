package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject
import ru.ozero.enginescore.DesktopByeDpiPortableSettings
import ru.ozero.enginescore.DesktopByeDpiSection

internal object DesktopBackupByeDpiDecoder {
    data class Section(val settings: DesktopByeDpiSettings, val hasSavedStrategies: Boolean)

    fun decodeSection(root: JSONObject, version: Int): Section {
        val section = DesktopByeDpiSection.decode(root, version)
        val value = section.settings
        return try {
            Section(
                value.toDesktop(),
                section.hasSavedStrategies,
            )
        } catch (_: Exception) {
            throw IOException("Backup ByeDPI settings are invalid")
        }
    }
}

internal fun DesktopByeDpiPortableSettings.toDesktop(): DesktopByeDpiSettings = DesktopByeDpiSettings(
    args = args,
    hostsMode = DesktopByeDpiHostsMode.valueOf(hostsMode),
    hosts = hosts,
    savedStrategies = savedStrategies.map {
        DesktopSavedByeDpiStrategy(it.id, it.name, it.args, it.pinned, it.addedAtMillis)
    },
    useUiMode = useUiMode,
    uiSettings = uiSettings,
    dnsServers = dnsServers,
)
