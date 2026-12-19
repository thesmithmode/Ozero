package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

/** Stores gfVPN v2 links, sources and the API key in a private file with atomic replacement. */
class DesktopGfVpnSettingsStore(file: Path = DesktopPaths.current.gfVpn()) {
    private val settingsFile = file.toAbsolutePath().normalize()
    private val directory = requireNotNull(settingsFile.parent) { "gfVPN settings file must have a parent directory" }

    @Synchronized
    fun load(): GfVpnV2Settings {
        if (!Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS)) return GfVpnV2Settings()
        requireReadable()
        return try {
            decode(JSONObject(Files.readString(settingsFile)))
        } catch (failure: org.json.JSONException) {
            throw IOException("Файл настроек gfVPN повреждён", failure)
        }
    }

    private fun requireReadable() {
        val message = when {
            !Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS) -> "Файл настроек gfVPN повреждён"
            Files.size(settingsFile) > MAX_FILE_BYTES -> "Файл настроек gfVPN слишком большой"
            else -> return
        }
        throw IOException(message)
    }

    @Synchronized
    fun save(settings: GfVpnV2Settings) {
        val content = encode(settings).toString().toByteArray(Charsets.UTF_8)
        if (content.size > MAX_FILE_BYTES) throw IOException("Настройки gfVPN слишком большие")
        Files.createDirectories(directory)
        val posix = "posix" in directory.fileSystem.supportedFileAttributeViews()
        val temporary = if (posix) {
            Files.createTempFile(directory, ".ozero-gfvpn-", ".tmp", PRIVATE_FILE)
        } else {
            Files.createTempFile(directory, ".ozero-gfvpn-", ".tmp")
        }
        try {
            if (!posix) setOwnerOnlyAcl(temporary)
            Files.write(temporary, content)
            try {
                Files.move(temporary, settingsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Файловая система не поддерживает атомарную запись настроек gfVPN", unsupported)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_BYTES = 4 * 1024 * 1024
        private val PRIVATE_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

        internal fun encode(settings: GfVpnV2Settings): JSONObject = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("manualLinks", settings.manualLinks)
            .put("subscriptionUrls", JSONArray(settings.subscriptionUrls))
            .put("backendSpec", settings.backendSpec)
            .put("backendApiKey", settings.backendApiKey)
            .put("selection", settings.selection)
            .put("lastRefreshMs", settings.lastRefreshMs)
            .put(
                "cachedLinks",
                JSONArray(
                    settings.cachedLinks.map { entry ->
                        JSONObject().put("link", entry.link).put("source", entry.source)
                            .apply { entry.country?.let { put("country", it) } }
                    },
                ),
            )

        internal fun decode(json: JSONObject): GfVpnV2Settings {
            if (json.optInt("version", -1) != FORMAT_VERSION) {
                throw IOException("Неподдерживаемая версия настроек gfVPN")
            }
            val urls = json.optJSONArray("subscriptionUrls") ?: JSONArray()
            val cached = json.optJSONArray("cachedLinks") ?: JSONArray()
            return GfVpnV2Settings(
                manualLinks = json.optString("manualLinks"),
                subscriptionUrls = (0 until urls.length()).map { urls.getString(it) },
                backendSpec = json.optString("backendSpec"),
                backendApiKey = json.optString("backendApiKey"),
                selection = json.optString("selection").ifEmpty { GfVpnNodeSelector.AUTO },
                lastRefreshMs = json.optLong("lastRefreshMs"),
                cachedLinks = (0 until cached.length()).map { index ->
                    val entry = cached.getJSONObject(index)
                    GfVpnCachedLink(
                        entry.getString("link"),
                        entry.getString("source"),
                        entry.optString("country").ifEmpty { null },
                    )
                },
            )
        }
    }
}
