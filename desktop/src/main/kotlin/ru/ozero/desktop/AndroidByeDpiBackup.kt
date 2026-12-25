package ru.ozero.desktop

import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategies
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategy
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import java.io.IOException
import java.util.UUID

/** Transfer only compatible commands and profile values, never Android's acceptance or test results. */
internal object AndroidByeDpiBackup {
    class Result(val settings: DesktopByeDpiSettings?, val skipped: Int)

    fun restore(root: JSONObject, previous: DesktopByeDpiSettings): Result {
        val source = if (root.has("settings")) root.getJSONObject("settings") else JSONObject()
        var skipped = 0
        var applied = false
        val current = if (ACTIVE_FIELDS.any(source::has)) {
            try {
                restoreActive(source, previous).also { applied = true }
            } catch (_: IllegalArgumentException) {
                skipped++
                previous
            } catch (_: IOException) {
                skipped++
                previous
            } catch (_: JSONException) {
                skipped++
                previous
            }
        } else {
            previous
        }
        val strategy = if (root.has("strategy")) root.getJSONObject("strategy") else null
        val strategies = strategy?.takeIf { it.has("savedStrategies") }?.getJSONArray("savedStrategies")
        var library = current.savedStrategies
        if (strategies != null) {
            for (index in 0 until strategies.length()) {
                val imported = restoreSaved(strategies.getJSONObject(index))
                if (imported != null && library.any { it.args == imported.args }) {
                    applied = true
                    continue
                }
                val updated = imported?.let { appendSaved(current, library, it) }
                if (updated == null) {
                    skipped++
                } else {
                    library = updated
                    applied = true
                }
            }
        }
        return Result(current.copy(savedStrategies = library).takeIf { applied }, skipped)
    }

    private fun appendSaved(
        current: DesktopByeDpiSettings,
        library: List<DesktopSavedByeDpiStrategy>,
        imported: DesktopSavedByeDpiStrategy,
    ): List<DesktopSavedByeDpiStrategy>? {
        if (library.size == DesktopSavedByeDpiStrategies.MAX_ENTRIES) return null
        val updated = library + imported
        return try {
            current.copy(savedStrategies = updated).persistedJson()
            updated
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun restoreActive(source: JSONObject, previous: DesktopByeDpiSettings): DesktopByeDpiSettings {
        val uiMode = when {
            source.has("bydpiUseUiMode") -> requireNotNull(source.get("bydpiUseUiMode") as? Boolean)
            source.has("bydpiUiSettingsJson") -> true
            source.has("bydpiWinningArgs") -> false
            else -> previous.useUiMode
        }
        val uiSettings = if (source.has("bydpiUiSettingsJson")) {
            val settings = requireNotNull(source.get("bydpiUiSettingsJson") as? String)
            val parsed = ByeDpiUiSettings.fromJson(settings)
            // Never silently turn a future/unsupported Android UI configuration into defaults.
            require(settings.isEmpty() || JSONObject(settings).similar(JSONObject(parsed.toJson())))
            parsed
        } else if (source.has("bydpiUseUiMode") && uiMode) {
            ByeDpiUiSettings.DEFAULT
        } else {
            previous.uiSettings
        }
        val args = if (source.has("bydpiWinningArgs")) {
            val raw = requireNotNull(source.get("bydpiWinningArgs") as? String).takeIf(String::isNotBlank)
                ?: if (source.has("bydpiUseUiMode")) EngineConfig.ByeDpi().args else previous.args
            requireNotNull(
                if (uiMode) ByeDpiDesktopArguments.parseSavedCommand(raw) else ByeDpiDesktopArguments.parse(raw),
            ).joinToString(" ")
        } else if (source.has("bydpiUseUiMode") && !uiMode) {
            EngineConfig.ByeDpi().args
        } else {
            previous.args
        }
        val mode = if (source.has("hostsMode")) {
            DesktopByeDpiHostsMode.valueOf(source.getString("hostsMode"))
        } else {
            previous.hostsMode
        }
        val hosts = if (source.has("hostsList")) {
            source.getString("hostsList").split(",").map(String::trim).filter(String::isNotEmpty)
        } else {
            previous.hosts
        }
        return previous.copy(
            args = args,
            useUiMode = uiMode,
            uiSettings = uiSettings,
            hostsMode = mode,
            hosts = DesktopByeDpiSettings.validateHosts(hosts),
        )
            .also { it.persistedJson() }
    }

    private fun restoreSaved(row: JSONObject): DesktopSavedByeDpiStrategy? {
        val args = ByeDpiDesktopArguments.parseSavedCommand(row.getString("command"))?.joinToString(" ") ?: return null
        val entry = DesktopSavedByeDpiStrategy(
            UUID.randomUUID().toString(),
            row.optString("name").trim(),
            args,
            row.getBoolean("isPinned"),
            System.currentTimeMillis(),
        )
        return try {
            DesktopSavedByeDpiStrategies.validate(listOf(entry))
            entry
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private val ACTIVE_FIELDS =
        setOf("bydpiWinningArgs", "bydpiUseUiMode", "bydpiUiSettingsJson", "hostsMode", "hostsList")
}
