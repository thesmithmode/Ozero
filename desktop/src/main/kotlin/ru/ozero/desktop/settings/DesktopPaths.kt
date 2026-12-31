package ru.ozero.desktop.settings

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties

internal class DesktopPaths(
    osName: String,
    private val home: Path,
    private val environment: Map<String, String>,
) {
    private val windows = osName.startsWith("windows", ignoreCase = true)
    private val homeConfig = home.resolve(".config")
    val configHome = if (windows) {
        absoluteEnv(environment, "APPDATA") ?: home.resolve("AppData/Roaming")
    } else {
        absoluteEnv(environment, "XDG_CONFIG_HOME") ?: homeConfig
    }
    private val config = configHome.resolve(if (windows) "Ozero" else "ozero")
    private val stateFiles = StateFiles(home, windows, environment)

    fun preferences(): Path = configFile("preferences.properties")
    fun warpProfiles(): Path = configFile("warp-profiles.json")
    fun routingPolicy(): Path = configFile("routing-policy.json")
    fun masqueProfile(): Path = configFile("masque-profile.json")
    fun singboxProfile(): Path = configFile("singbox-profile.json")
    fun servers(): Path = configFile("servers.json")
    fun fptnToken(): Path = configFile("fptn-token.json")
    fun gfVpn(): Path = configFile("gfvpn-v2.json")
    fun backupRollbackJournal(): Path = config.resolve("desktop/backup-rollback.bin")

    fun byeDpi(): Path = configFile(
        "byedpi-settings.json",
        configHome.resolve("Ozero/desktop/byedpi-settings.json"),
        homeConfig.resolve("Ozero/desktop/byedpi-settings.json"),
    )

    fun subscriptions(): Path {
        val name = "desktop-subscriptions.json"
        val legacy = if (windows) absoluteEnv(environment, "APPDATA") ?: home else homeConfig
        return configFile(name, legacy.resolve(if (windows) "OzeroVPN" else "ozero-vpn").resolve(name))
    }

    fun urNetwork(): Path {
        val legacy = absoluteEnv(environment, "APPDATA") ?: homeConfig
        return migrate(config.resolve("urnetwork"), listOf(legacy.resolve("Ozero/urnetwork")), directory = true)
    }

    /** Executable runtime staging must not depend on the mount flags of java.io.tmpdir. */
    fun runtimeCache(): Path =
        (absoluteEnv(environment, "XDG_CACHE_HOME") ?: home.resolve(".cache")).resolve("ozero/runtime")

    fun trafficHistory(): Path = stateFiles.resolve("traffic-history.json")
    fun byeDpiStrategySettings(): Path = configFile("byedpi-strategy-settings.json")
    fun byeDpiStrategyHistory(): Path = stateFiles.resolve("byedpi-strategy-history.json")

    /** Cache of refreshed sing-box rule-sets; the root helper accepts only a directory ending in ozero/rulesets. */
    fun ruleSets(): Path = stateFiles.ruleSets

    fun log(): Path {
        stateFiles.resolve("logs/desktop.log.1")
        return stateFiles.resolve("logs/desktop.log")
    }

    private fun configFile(name: String, vararg previous: Path): Path {
        val fallback = if (windows) home.resolve("AppData/Roaming/Ozero") else homeConfig.resolve("ozero")
        val relative = "desktop/$name"
        return migrate(config.resolve(relative), listOf(fallback.resolve(relative), *previous))
    }

    private class StateFiles(home: Path, windows: Boolean, environment: Map<String, String>) {
        private val fallback = home.resolve(if (windows) "AppData/Local" else ".local/state")
        private val stateHome = absoluteEnv(environment, if (windows) "LOCALAPPDATA" else "XDG_STATE_HOME") ?: fallback
        private val state = stateHome.resolve(if (windows) "Ozero" else "ozero")
        val ruleSets = stateHome.resolve("ozero/rulesets")

        fun resolve(relative: String): Path {
            val previous = listOf(
                fallback.resolve(state.fileName).resolve(relative),
                stateHome.resolve("ozero/$relative"),
                fallback.resolve("ozero/$relative"),
            )
            return migrate(state.resolve(relative), previous)
        }
    }

    companion object {
        val current: DesktopPaths
            get() = DesktopPaths(
                System.getProperty("os.name", ""),
                Path.of(System.getProperty("user.home")).toAbsolutePath().normalize(),
                System.getenv(),
            )

        private val migrationLock = Any()
        private val privateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        private val privateDirectory =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

        private fun migrate(target: Path, candidates: List<Path>, directory: Boolean = false): Path {
            val sources = candidates.distinct().filter { it != target }
            if (sources.none { Files.exists(it, NOFOLLOW_LINKS) }) return target
            return synchronized(migrationLock) {
                Files.createDirectories(target.parent)
                val marker = target.resolveSibling(".${target.fileName}.migration")
                FileChannel.open(marker, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                    channel.lock().use {
                        if (channel.size() == 0L) {
                            if (Files.exists(target, NOFOLLOW_LINKS) ||
                                sources.any { source -> migrateSource(source, target, directory) }
                            ) {
                                channel.write(ByteBuffer.wrap(byteArrayOf(1)))
                                channel.force(true)
                            }
                        }
                    }
                }
                target
            }
        }

        private fun migrateSource(source: Path, target: Path, directory: Boolean): Boolean {
            if (directory) {
                if (!Files.isDirectory(source, NOFOLLOW_LINKS)) return false
                copyDirectory(source, target)
            } else {
                if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) return false
                val temporary = if (hasPosix(target)) {
                    Files.createTempFile(target.parent, ".ozero-migration-", ".tmp", privateFile)
                } else {
                    Files.createTempFile(target.parent, ".ozero-migration-", ".tmp")
                }
                try {
                    copyVerified(source, temporary)
                    if (!isReadableLegacyFile(temporary, source.fileName.toString())) return false
                    Files.move(temporary, target, ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            }
            return true
        }

        private fun isReadableLegacyFile(source: Path, legacyName: String): Boolean = try {
            when (legacyName.substringAfterLast('.')) {
                "json" -> {
                    val stored = Files.readAllBytes(source)
                    val codec = DesktopProtectedStoreCodec.current()
                    val decoded = try {
                        codec.decode(stored)
                    } finally {
                        stored.fill(0)
                    }
                    try {
                        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoded)).toString()
                        val parser = JSONTokener(text)
                        parser.nextValue() is JSONObject && parser.nextClean() == 0.toChar()
                    } finally {
                        decoded.fill(0)
                    }
                }

                "properties" -> {
                    Files.newInputStream(source, NOFOLLOW_LINKS).use { Properties().load(it) }
                    true
                }

                else -> true
            }
        } catch (_: CharacterCodingException) {
            false
        } catch (_: JSONException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

        private fun copyDirectory(source: Path, target: Path) {
            val temporary = if (hasPosix(target)) {
                Files.createTempDirectory(target.parent, ".ozero-migration-", privateDirectory)
            } else {
                Files.createTempDirectory(target.parent, ".ozero-migration-")
            }
            try {
                Files.walk(source).use { paths ->
                    paths.skip(1).forEach { child ->
                        val destination = temporary.resolve(source.relativize(child))
                        when {
                            Files.isDirectory(child, NOFOLLOW_LINKS) -> Files.createDirectory(destination)
                            Files.isRegularFile(child, NOFOLLOW_LINKS) -> {
                                if (hasPosix(destination)) Files.createFile(destination, privateFile)
                                copyVerified(child, destination)
                            }
                            else -> throw IOException("Legacy URnetwork data contains an unsupported entry")
                        }
                    }
                }
                Files.move(temporary, target, ATOMIC_MOVE)
            } finally {
                if (Files.exists(temporary, NOFOLLOW_LINKS)) {
                    Files.walk(temporary).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                    }
                }
            }
        }

        private fun copyVerified(source: Path, target: Path) {
            val expectedSize = Files.size(source)
            Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(target).use { output -> input.transferTo(output) }
            }
            if (Files.size(target) != expectedSize || !sha256(source).contentEquals(sha256(target))) {
                throw IOException("Desktop migration copy verification failed")
            }
            if (hasPosix(target)) Files.setPosixFilePermissions(target, privateFile.value())
            FileChannel.open(target, WRITE).use { it.force(true) }
        }

        private fun sha256(path: Path): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                DigestInputStream(input, hash).use { it.transferTo(OutputStream.nullOutputStream()) }
            }
            return hash.digest()
        }

        private fun hasPosix(path: Path): Boolean = "posix" in path.fileSystem.supportedFileAttributeViews()
    }
}

private fun absoluteEnv(environment: Map<String, String>, name: String): Path? = try {
    environment[name]?.let(Path::of)?.takeIf(Path::isAbsolute)?.normalize()
} catch (_: InvalidPathException) {
    null
}
