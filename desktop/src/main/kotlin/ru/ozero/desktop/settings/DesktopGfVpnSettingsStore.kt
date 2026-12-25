package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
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
        return savedSettings() ?: GfVpnV2Settings()
    }

    @Synchronized
    internal fun savedSettings(strictBackup: Boolean = false): GfVpnV2Settings? = snapshot()?.let { bytes ->
        try {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            if (strictBackup) decodeLocalForBackup(json) else decode(json)
        } catch (failure: org.json.JSONException) {
            throw IOException("Файл настроек gfVPN повреждён", failure)
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    internal fun snapshot(): ByteArray? {
        if (!Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS)) return null
        requireReadable()
        val bytes = Files.newInputStream(settingsFile, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_FILE_BYTES + 1)
        }
        if (bytes.size > MAX_FILE_BYTES) throw IOException("Файл настроек gfVPN слишком большой")
        return bytes
    }

    @Synchronized
    internal fun restoreSnapshot(content: ByteArray?) {
        if (content != null) {
            writePrivate(content)
        } else if (Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS)) {
            requireReadable()
            Files.delete(settingsFile)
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
        val content = encodeLocal(settings).toString().toByteArray(Charsets.UTF_8)
        try {
            writePrivate(content)
        } finally {
            content.fill(0)
        }
    }

    private fun writePrivate(content: ByteArray) {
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
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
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
                JSONArray(settings.cachedLinks.map(::encodeLink)),
            )

        private fun encodeLink(entry: GfVpnCachedLink): JSONObject =
            JSONObject().put("link", entry.link).put("source", entry.source)
                .apply { entry.country?.let { put("country", it) } }

        private fun encodeLocal(settings: GfVpnV2Settings): JSONObject = encode(settings).apply {
            if (settings.lastRefreshIncomplete) put("lastRefreshIncomplete", true)
        }

        // The persisted UTF-8 JSON can exceed the store cap even when every individual
        // source body was within its limit. Preserve the exact selected node and
        // distribute the available space among configured sources without changing provider order.
        internal fun boundRefreshedCache(
            settings: GfVpnV2Settings,
            selectedLink: String?,
            failedSources: Set<String>,
        ): GfVpnV2Settings {
            val links = settings.cachedLinks
            val baseSize = encodeLocal(settings.copy(cachedLinks = emptyList()))
                .toString().toByteArray(Charsets.UTF_8).size
            var remaining = MAX_FILE_BYTES - baseSize
            if (remaining < 0) throw IOException("Настройки gfVPN слишком большие")
            val sizes = links.map { encodeLink(it).toString().toByteArray(Charsets.UTF_8).size }
            if (sizes.sumOf(Int::toLong) + (links.size - 1).coerceAtLeast(0) <= remaining) return settings
            val kept = mutableSetOf<Int>()
            fun admit(index: Int): Boolean {
                if (index in kept) return true
                val cost = sizes[index] + if (kept.isEmpty()) 0 else 1
                if (cost > remaining) return false
                kept += index
                remaining -= cost
                return true
            }
            val selected = selectedLink?.let { link -> links.indexOfFirst { it.link == link } } ?: -1
            if (selected >= 0 && !admit(selected)) throw IOException("Выбранный сервер gfVPN не помещается в кэш")
            fun admitBySource(indices: List<Int>) {
                val queues = indices.groupBy { links[it].source }.values.map { ArrayDeque(it) }
                while (remaining > 0 && queues.any { it.isNotEmpty() }) {
                    queues.forEach { queue -> if (queue.isNotEmpty()) admit(queue.removeFirst()) }
                }
            }
            // Preserve offline fallback nodes from failed sources before considering
            // newly fetched ones. Fair admission distributes unavoidable truncation.
            val (retained, fresh) = links.indices.partition { links[it].source in failedSources }
            admitBySource(retained)
            admitBySource(fresh)
            return settings.copy(cachedLinks = links.filterIndexed { index, _ -> index in kept })
        }

        // This is operational metadata, not portable configuration. Older archive readers keep
        // the same strict schema; only a locally stored file may include the retry state.
        private fun decodeLocalForBackup(json: JSONObject): GfVpnV2Settings {
            val retry = json.remove("lastRefreshIncomplete")
            if (retry != null && retry !is Boolean) throw IOException("Некорректное состояние обновления gfVPN")
            return decodeBackup(json).copy(lastRefreshIncomplete = retry == true)
        }

        /** An archive is portable input: reject invalid shapes instead of optString coercion or dropping data. */
        internal fun decodeBackup(json: JSONObject): GfVpnV2Settings {
            val fields = setOf(
                "version", "manualLinks", "subscriptionUrls", "backendSpec", "backendApiKey",
                "selection", "lastRefreshMs", "cachedLinks"
            )
            val strings = listOf("manualLinks", "backendSpec", "backendApiKey", "selection")
            val urls = json.optJSONArray("subscriptionUrls")
            val links = json.optJSONArray("cachedLinks")
            val timestamp = (json.opt("lastRefreshMs") as? Number)?.toString()?.toLongOrNull()
            val valid = json.toString().toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES &&
                json.keys().asSequence().toSet() == fields &&
                json.opt("version") == FORMAT_VERSION &&
                timestamp != null &&
                timestamp >= 0 &&
                strings.all { json.opt(it) is String } &&
                urls != null &&
                links != null &&
                (0 until urls.length()).all { urls.opt(it) is String } &&
                (0 until links.length()).all { index ->
                    val entry = links.optJSONObject(index) ?: return@all false
                    entry.keys().asSequence().all { it in setOf("link", "source", "country") } &&
                        entry.opt("link") is String &&
                        entry.opt("source") is String &&
                        (!entry.has("country") || entry.opt("country") is String)
                }
            if (!valid) {
                throw IOException("Некорректная секция gfVPN в резервной копии")
            }
            return decode(json)
        }

        internal fun decode(json: JSONObject): GfVpnV2Settings {
            if (json.optInt("version", -1) != FORMAT_VERSION) {
                throw IOException("Неподдерживаемая версия настроек gfVPN")
            }
            val incomplete = json.opt("lastRefreshIncomplete")
            if (incomplete != null && incomplete !is Boolean) {
                throw IOException("Некорректное состояние обновления gfVPN")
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
                lastRefreshIncomplete = incomplete == true,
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
