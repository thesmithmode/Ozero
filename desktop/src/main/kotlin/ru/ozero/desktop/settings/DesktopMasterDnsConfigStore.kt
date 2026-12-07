package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONArray
import org.json.JSONObject

data class DesktopMasterDnsConfig(
    val configToml: String = "",
    val resolvers: List<String> = emptyList(),
) {
    init {
        require(configToml.toByteArray(Charsets.UTF_8).size <= MAX_MASTER_DNS_TOML_BYTES) {
            "MasterDNS config is too large"
        }
        require(resolvers.size <= MAX_MASTER_DNS_RESOLVERS && resolvers.all(::isValidMasterDnsResolver)) {
            "MasterDNS resolvers must be a bounded list of hostnames or IP addresses"
        }
    }
}

/** Stores MasterDNS TOML, which may contain a client encryption key, in a private file. */
class DesktopMasterDnsConfigStore(
    file: Path = defaultMasterDnsConfigFile(),
) {
    private val configFile = file.toAbsolutePath().normalize()
    private val directory = configFile.parent
        ?: throw IllegalArgumentException("MasterDNS config file must have a parent directory")

    @Synchronized
    fun load(): DesktopMasterDnsConfig {
        if (!Files.exists(configFile, LinkOption.NOFOLLOW_LINKS)) return DesktopMasterDnsConfig()
        validateRegularFile()
        if (Files.size(configFile) > MAX_FILE_BYTES) throw IOException("MasterDNS config file exceeds the size limit")
        val root = try {
            JSONObject(Files.readString(configFile, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IOException("MasterDNS config file is invalid")
        }
        if (root.keys().asSequence().toSet() != ROOT_FIELDS ||
            root.optInt("version", -1) != FORMAT_VERSION ||
            root.opt("configToml") !is String ||
            root.opt("resolvers") !is JSONArray
        ) {
            throw IOException("MasterDNS config file has an unsupported format")
        }
        val toml = root.getString("configToml")
        if (toml.toByteArray(Charsets.UTF_8).size > MAX_TOML_BYTES) {
            throw IOException("MasterDNS config is too large")
        }
        val resolversJson = root.getJSONArray("resolvers")
        if (resolversJson.length() > MAX_RESOLVERS) throw IOException("Too many MasterDNS resolvers")
        val resolvers = (0 until resolversJson.length()).map { index ->
            val resolver = resolversJson.opt(index)
            if (resolver !is String || !isValidMasterDnsResolver(resolver)) {
                throw IOException("MasterDNS resolver is invalid")
            }
            resolver
        }
        return DesktopMasterDnsConfig(toml, resolvers)
    }

    @Synchronized
    @Throws(IOException::class)
    fun save(config: DesktopMasterDnsConfig) {
        require(config.configToml.toByteArray(Charsets.UTF_8).size <= MAX_TOML_BYTES) {
            "MasterDNS config is too large"
        }
        require(config.resolvers.size <= MAX_RESOLVERS && config.resolvers.all(::isValidMasterDnsResolver)) {
            "MasterDNS resolvers must be a bounded list of hostnames or IP addresses"
        }
        val content = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("configToml", config.configToml)
            .put("resolvers", JSONArray(config.resolvers))
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (content.size > MAX_FILE_BYTES) throw IOException("MasterDNS config file exceeds the size limit")
        Files.createDirectories(directory)
        setPrivateDirectoryPermissions(directory)
        validateRegularFile()
        val temporary = createPrivateTempFile()
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(
                    temporary,
                    configFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic MasterDNS config replacement", unsupported)
            }
            setPrivateFilePermissions(configFile)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun validateRegularFile() {
        if (Files.exists(configFile, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(configFile))
        ) {
            throw IOException("MasterDNS config path is not a regular file")
        }
    }

    private fun createPrivateTempFile(): Path = if (supportsPosixPermissions()) {
        Files.createTempFile(
            directory,
            TEMP_FILE_PREFIX,
            TEMP_FILE_SUFFIX,
            PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS),
        )
    } else {
        Files.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
    }

    private fun setPrivateDirectoryPermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, DIRECTORY_PERMISSIONS)
    }

    private fun setPrivateFilePermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, FILE_PERMISSIONS)
    }

    private fun supportsPosixPermissions(): Boolean =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_BYTES = 140_000
        private const val MAX_TOML_BYTES = 128 * 1024
        private const val MAX_RESOLVERS = 128
        private const val TEMP_FILE_PREFIX = ".ozero-masterdns-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val WINDOWS_CONFIG = "AppData/Roaming"
        private val ROOT_FIELDS = setOf("version", "configToml", "resolvers")
        private val FILE_PERMISSIONS = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        private fun defaultMasterDnsConfigFile(): Path {
            val osName = System.getProperty("os.name", "").lowercase()
            val home = System.getProperty("user.home")
                ?.takeIf(String::isNotBlank)
                ?.let { Paths.get(it).toAbsolutePath().normalize() }
                ?: throw IllegalStateException("The user home directory is not configured")
            val configRoot = when {
                osName.startsWith("windows") -> {
                    val appData = System.getenv("APPDATA")
                        ?.takeIf(String::isNotBlank)
                        ?.let { Paths.get(it) }
                        ?.takeIf { it.isAbsolute }
                        ?: home.resolve(WINDOWS_CONFIG)
                    appData.resolve("Ozero")
                }
                osName.startsWith("linux") -> {
                    val xdg = System.getenv("XDG_CONFIG_HOME")
                        ?.takeIf(String::isNotBlank)
                        ?.let { Paths.get(it) }
                        ?.takeIf { it.isAbsolute }
                    (xdg ?: home.resolve(".config")).resolve("ozero")
                }
                else -> throw UnsupportedOperationException("Desktop MasterDNS config supports Windows and Linux only")
            }
            return configRoot.resolve("desktop").resolve("masterdns-config.json")
        }
    }
}

private const val MAX_MASTER_DNS_TOML_BYTES = 128 * 1024
private const val MAX_MASTER_DNS_RESOLVERS = 128
private val MASTER_DNS_RESOLVER = Regex("[A-Za-z0-9._:-]{1,253}")

private fun isValidMasterDnsResolver(value: String): Boolean =
    MASTER_DNS_RESOLVER.matches(value) && value.any(Char::isLetterOrDigit)
