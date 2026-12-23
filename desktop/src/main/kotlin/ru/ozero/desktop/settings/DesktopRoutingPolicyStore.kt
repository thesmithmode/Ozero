package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingPresets

class DesktopRoutingPolicyStore(
    file: Path = DesktopPaths.current.routingPolicy(),
) {
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()
    private val policyFile = file.toAbsolutePath().normalize()
    private val directory = policyFile.parent
        ?: throw IllegalArgumentException("Routing policy file must have a parent directory")

    @Synchronized
    @Throws(IOException::class)
    fun load(): DesktopRoutingPolicy {
        validatePathComponents(policyFile, requireLeaf = false)
        if (!Files.exists(policyFile, LinkOption.NOFOLLOW_LINKS)) return defaultPolicy()
        validateRegularFile(policyFile)
        return decode(readBounded(policyFile, "Routing policy file"))
    }

    /**
     * Loads routing model v3. Older v1/v2 files are migrated in memory (and written back as v3 on the next
     * [saveConfig]); a missing file yields the platform default: the «Россия» preset on Linux, full tunnel on
     * Windows where Direct routing is unavailable under the kill switch.
     */
    @Throws(IOException::class)
    fun loadConfig(osName: String = System.getProperty("os.name").orEmpty()): RoutingConfig =
        loadSnapshot(osName).config

    internal class RoutingSnapshot(val config: RoutingConfig, val legacy: DesktopRoutingPolicy?)

    /** Config and proof policy must describe the same read, even if somebody saves new rules during startup. */
    @Synchronized
    internal fun loadSnapshot(osName: String = System.getProperty("os.name").orEmpty()): RoutingSnapshot {
        val bytes = snapshot() ?: return RoutingSnapshot(defaultConfig(osName), null)
        return try {
            val json = decodeUtf8(bytes)
            val config = DesktopRoutingConfigJson.fromJson(json)
            val legacy = if (org.json.JSONObject(json).getInt("version") in 1..2) {
                DesktopRoutingPolicyJson.fromJson(json)
            } else {
                null
            }
            RoutingSnapshot(config, legacy)
        } catch (failure: IllegalArgumentException) {
            throw IOException("Routing policy JSON is invalid", failure)
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    @Throws(IOException::class)
    fun saveConfig(config: RoutingConfig) {
        val bytes = try {
            DesktopRoutingConfigJson.toJson(config).toByteArray(StandardCharsets.UTF_8)
        } catch (failure: IllegalArgumentException) {
            throw IOException("Routing policy cannot be encoded", failure)
        }
        ensurePrivateDirectory()
        writeAtomically(policyFile, bytes)
        mutableRevision.value += 1
    }

    @Synchronized
    @Throws(IOException::class)
    fun save(policy: DesktopRoutingPolicy) {
        val bytes = encode(policy)
        ensurePrivateDirectory()
        writeAtomically(policyFile, bytes)
        mutableRevision.value += 1
    }

    @Synchronized
    @Throws(IOException::class)
    fun importPolicy(path: Path): DesktopRoutingPolicy {
        val source = path.toAbsolutePath().normalize()
        validatePathComponents(source, requireLeaf = true)
        validateRegularFile(source)
        val policy = decode(readBounded(source, "Routing policy import"))
        save(policy)
        return policy
    }

    @Synchronized
    @Throws(IOException::class)
    fun exportPolicy(path: Path, policy: DesktopRoutingPolicy = load()) {
        val destination = path.toAbsolutePath().normalize()
        if (destination == policyFile) throw IOException("Routing policy export cannot overwrite the live policy file")
        validatePathComponents(destination, requireLeaf = false)
        val parent = destination.parent ?: throw IOException("Routing policy export path must have a parent directory")
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Routing policy export directory is not available")
        }
        val bytes = encode(policy)
        writeAtomically(destination, bytes)
    }

    /** Only an explicitly saved policy belongs in an archive; absent means preserve the recipient's configuration. */
    @Synchronized
    internal fun backupConfig(): RoutingConfig? = snapshot()?.let { bytes ->
        try {
            DesktopRoutingConfigJson.fromJson(decodeUtf8(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    internal fun snapshot(): ByteArray? {
        validatePathComponents(policyFile, requireLeaf = false)
        if (Files.notExists(policyFile, LinkOption.NOFOLLOW_LINKS)) return null
        validateRegularFile(policyFile)
        return readBounded(policyFile, "Routing policy file")
    }

    @Synchronized
    internal fun restoreSnapshot(bytes: ByteArray?) {
        validatePathComponents(policyFile, requireLeaf = false)
        validateRegularFile(policyFile)
        if (bytes == null) {
            Files.deleteIfExists(policyFile)
        } else {
            ensurePrivateDirectory()
            writeAtomically(policyFile, bytes)
        }
        mutableRevision.value += 1
    }

    private fun encode(policy: DesktopRoutingPolicy): ByteArray = try {
        DesktopRoutingPolicyJson.toJson(policy).toByteArray(StandardCharsets.UTF_8).also { bytes ->
            if (bytes.size > MAX_FILE_BYTES) throw IOException("Routing policy file exceeds the size limit")
        }
    } catch (failure: IllegalArgumentException) {
        throw IOException("Routing policy cannot be encoded", failure)
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("Routing", "Parse stored routing policy", failure)
        throw IOException("Routing policy JSON is not valid UTF-8")
    }

    private fun decode(bytes: ByteArray): DesktopRoutingPolicy {
        val json = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Routing", "Parse stored routing policy", failure)
            throw IOException("Routing policy JSON is not valid UTF-8")
        }
        return try {
            DesktopRoutingPolicyJson.fromJson(json)
        } catch (failure: IllegalArgumentException) {
            throw IOException("Routing policy JSON is invalid", failure)
        }
    }

    private fun readBounded(path: Path, description: String): ByteArray {
        val bytes = try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
                it.readNBytes(MAX_FILE_BYTES.toInt() + 1)
            }
        } catch (failure: IOException) {
            throw IOException("$description could not be read", failure)
        }
        if (bytes.size > MAX_FILE_BYTES) throw IOException("$description exceeds the size limit")
        return bytes
    }

    private fun writeAtomically(destination: Path, bytes: ByteArray) {
        validatePathComponents(destination, requireLeaf = false)
        validateRegularFile(destination)
        val parent = destination.parent ?: throw IOException("Routing policy path must have a parent directory")
        val temporary = createPrivateTempFile(parent)
        try {
            setPrivateFilePermissions(temporary)
            FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            validatePathComponents(destination, requireLeaf = false)
            validateRegularFile(destination)
            try {
                Files.move(
                    temporary,
                    destination,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic routing policy replacement", unsupported)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun ensurePrivateDirectory() {
        val root = directory.root ?: throw IOException("Routing policy directory must be absolute")
        var current = root
        directory.forEach { component ->
            current = current.resolve(component)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                validateDirectory(current)
            } else {
                try {
                    if (current == directory && supportsPosixPermissions()) {
                        Files.createDirectory(current, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS))
                    } else {
                        Files.createDirectory(current)
                    }
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    validateDirectory(current)
                }
            }
        }
        validatePathComponents(directory, requireLeaf = true)
        setPrivateDirectoryPermissions(directory)
    }

    private fun validatePathComponents(path: Path, requireLeaf: Boolean) {
        val absolute = path.toAbsolutePath().normalize()
        var current = absolute.root ?: throw IOException("Routing policy path must be absolute")
        val components = absolute.iterator().asSequence().toList()
        components.forEachIndexed { index, component ->
            current = current.resolve(component)
            val leaf = index == components.lastIndex
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)) {
                    throw IOException("Routing policy path cannot contain symbolic links")
                }
                if (!leaf && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("Routing policy parent path is not a directory")
                }
            } else if (requireLeaf) {
                throw IOException("Routing policy path is not available")
            }
        }
    }

    private fun validateDirectory(path: Path) {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Routing policy directory path is not a real directory")
        }
    }

    private fun validateRegularFile(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        ) {
            throw IOException("Routing policy path is not a regular file")
        }
    }

    private fun createPrivateTempFile(parent: Path): Path = if (supportsPosixPermissions()) {
        Files.createTempFile(
            parent,
            TEMP_FILE_PREFIX,
            TEMP_FILE_SUFFIX,
            PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS),
        )
    } else {
        Files.createTempFile(parent, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
    }

    private fun setPrivateDirectoryPermissions(path: Path) {
        if (supportsPosixPermissions()) {
            posixView(path).setPermissions(DIRECTORY_PERMISSIONS)
        } else {
            setOwnerOnlyAcl(path)
        }
    }

    private fun setPrivateFilePermissions(path: Path) {
        if (supportsPosixPermissions()) {
            posixView(path).setPermissions(FILE_PERMISSIONS)
        } else {
            setOwnerOnlyAcl(path)
        }
    }

    private fun supportsPosixPermissions(): Boolean =
        "posix" in policyFile.fileSystem.supportedFileAttributeViews()

    companion object {
        private const val MAX_FILE_BYTES = DesktopRoutingPolicyJson.MAX_JSON_BYTES.toLong()
        private const val TEMP_FILE_PREFIX = ".ozero-routing-policy-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private val FILE_PERMISSIONS = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )

        fun defaultConfig(osName: String = System.getProperty("os.name").orEmpty()): RoutingConfig =
            if (osName.startsWith("Windows", ignoreCase = true)) {
                RoutingPresets.fullTunnel()
            } else {
                RoutingPresets.russia()
            }

        fun defaultPolicy(): DesktopRoutingPolicy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            rules = emptyList(),
        )
    }
}

private fun posixView(path: Path): PosixFileAttributeView =
    Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        ?: throw IOException("Filesystem does not support private routing policy permissions")

internal fun setOwnerOnlyAcl(path: Path) {
    val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        ?: throw IOException("Filesystem does not support private settings ACLs")
    val owner = try {
        Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
    } catch (failure: IOException) {
        throw IOException("Settings owner could not be verified", failure)
    }
    val ownerEntry = AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
        .build()
    try {
        view.setAcl(listOf(ownerEntry))
    } catch (failure: IOException) {
        throw IOException("Settings owner-only permissions could not be set", failure)
    }
}
