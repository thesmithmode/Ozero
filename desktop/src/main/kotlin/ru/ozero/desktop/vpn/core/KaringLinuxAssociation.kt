package ru.ozero.desktop.vpn.core

import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import ru.ozero.desktop.DesktopVpnRouteOwner

/** The packaged desktop entry can lack MIME registration; explicit XDG choices always take precedence. */
internal object KaringLinuxAssociation {
    private const val OFFICIAL_DESKTOP = "/usr/share/applications/karing.desktop"
    private val officialDesktop = Path.of(OFFICIAL_DESKTOP)
    private val officialExecutable = Path.of("/opt/karing/karing")
    private val mimeSections = setOf("Default Applications", "Added Associations", "Removed Associations")
    private const val scheme = "x-scheme-handler/karing"

    internal fun admittedCandidate(
        connect: Boolean,
        expected: DesktopVpnRouteOwner?,
        handler: () -> String,
        desktop: () -> KaringScheme.DesktopEntry?,
        verify: (KaringScheme.DesktopEntry) -> Boolean,
    ): KaringLinuxDesktop.Candidate? = runCatching {
        if ((!connect && expected == null) || handler().trim().isNotEmpty()) return null
        val entry = desktop() ?: return null
        if (entry.path != OFFICIAL_DESKTOP || !verify(entry)) return null
        KaringLinuxDesktop.candidate(entry)?.takeIf { it.packageProof }
    }.getOrNull()

    fun officialUnassociated(desktop: KaringScheme.DesktopEntry): Boolean = runCatching {
        if (desktop.path != OFFICIAL_DESKTOP || !secureRootFile(officialDesktop)) return false
        val candidate = KaringLinuxDesktop.candidate(desktop) ?: return false
        if (!candidate.packageProof) return false
        if (KaringLinuxExecutable.resolveLinuxExecutable(candidate.token) != officialExecutable) return false
        if (!KaringLinuxExecutable.verifiedKaringDeb(officialExecutable)) return false
        val owner = KaringLinuxExecutable.linuxPackageQuery(listOf("/usr/bin/dpkg-query", "-S", desktop.path)).trim()
        if (owner != "karing: ${desktop.path}") return false
        val directories = xdgDirectories()
        if (directories.data.count { entryExists(it.resolve("applications/karing.desktop")) } != 1) return false
        if (directories.data.none { it.resolve("applications/karing.desktop") == officialDesktop }) return false
        directories.data.all { noOtherSchemeHandler(it.resolve("applications")) } &&
            directories.mime.all(::noExplicitSchemeChoice)
    }.getOrDefault(false)

    internal fun noSchemeChoice(content: String): Boolean {
        if ('\u0000' in content) return false
        var section = ""
        for (raw in content.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#") || line.isEmpty()) continue
            if (line.startsWith("[")) {
                if (!line.endsWith("]")) return false
                section = line.substring(1, line.length - 1)
            } else if (
                section in mimeSections &&
                '=' in line &&
                line.substringBefore('=').trim().equals(scheme, ignoreCase = true)
            ) {
                return false
            }
        }
        return true
    }

    internal fun claimsScheme(content: String): Boolean {
        var section = ""
        for (raw in content.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                section = line.removePrefix("[").removeSuffix("]")
            }
            val isMimeLine = section == "Desktop Entry" &&
                '=' in line &&
                line.substringBefore('=').trim() == "MimeType"
            if (!isMimeLine) continue
            val entries = line.substringAfter('=').split(';')
            if (entries.any { it.trim().equals(scheme, ignoreCase = true) }) return true
        }
        return false
    }

    private data class Directories(val data: List<Path>, val mime: List<Path>)

    private fun xdgDirectories(): Directories {
        val userHome = Path.of(System.getProperty("user.home"))
        val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf(String::isNotBlank)
            ?: userHome.resolve(".local/share").toString()
        val dataDirs = System.getenv("XDG_DATA_DIRS")?.takeIf(String::isNotBlank) ?: "/usr/local/share:/usr/share"
        val configHome = System.getenv("XDG_CONFIG_HOME")?.takeIf(String::isNotBlank)
            ?: userHome.resolve(".config").toString()
        val configDirs = System.getenv("XDG_CONFIG_DIRS")?.takeIf(String::isNotBlank) ?: "/etc/xdg"
        val data = paths(dataHome, dataDirs)
        return Directories(data, (paths(configHome, configDirs) + data.map { it.resolve("applications") }).distinct())
    }

    private fun paths(home: String, others: String): List<Path> = (listOf(home) + others.split(':')).map {
        Path.of(it).also { path -> require(path.isAbsolute && path.normalize() == path) }
    }.distinct()

    internal fun noExplicitSchemeChoice(directory: Path): Boolean {
        if (Files.notExists(directory)) return true
        if (!Files.isDirectory(directory)) return false
        val files = mutableSetOf(directory.resolve("mimeapps.list"), directory.resolve("defaults.list"))
        Files.newDirectoryStream(directory, "*-mimeapps.list").use { entries ->
            for (entry in entries) {
                if (files.size >= 256) return false
                files.add(entry)
            }
        }
        return files.all { file ->
            if (!entryExists(file)) return@all true
            if (!Files.isRegularFile(file)) return@all false
            val bytes = Files.newInputStream(file).use { it.readNBytes(65_537) }
            if (bytes.size > 65_536) return@all false
            val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            noSchemeChoice(text)
        }
    }

    /** Desktop file IDs may include subdirectories; do not overlook nested scheme handlers. */
    internal fun noOtherSchemeHandler(directory: Path): Boolean = runCatching {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return true
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false
        var admitted = true
        var count = 0
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (++count > 4_096) {
                    admitted = false
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                val limitExceeded = ++count > 4_096
                val unsafeDirectory = attributes.isDirectory ||
                    (attributes.isSymbolicLink && Files.isDirectory(path))
                if (limitExceeded || unsafeDirectory) {
                    admitted = false
                    return FileVisitResult.TERMINATE
                }
                if (path == officialDesktop || !path.fileName.toString().endsWith(".desktop")) {
                    return FileVisitResult.CONTINUE
                }
                if (!Files.isRegularFile(path)) {
                    admitted = false
                    return FileVisitResult.TERMINATE
                }
                val bytes = Files.newInputStream(path).use { it.readNBytes(65_537) }
                if (bytes.size > 65_536) {
                    admitted = false
                    return FileVisitResult.TERMINATE
                }
                val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                if ('\u0000' in text || claimsScheme(text)) {
                    admitted = false
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }
        }
        Files.walkFileTree(directory, EnumSet.noneOf(FileVisitOption::class.java), 32, visitor)
        admitted
    }.getOrDefault(false)

    private fun entryExists(path: Path): Boolean {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        require(Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
        return false
    }

    private fun secureRootFile(path: Path): Boolean {
        if (path.toRealPath() != path || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        var current: Path? = path
        while (current != null) {
            val uid = (Files.getAttribute(current, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
            val mode = (Files.getAttribute(current, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
            if (uid != 0L || mode and 0x12L != 0L) return false
            current = current.parent
        }
        return true
    }
}
