package ru.ozero.desktop.vpn.windows.service

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import ru.ozero.desktop.engines.singbox.WindowsPolicySocksSocketOwnership

internal data class WindowsDirectProcessFacts(val parentPid: Long, val started: Instant, val executable: Path)

/** Captures the authenticated UI's exact pinned classifier process and checks each live TCP pair. */
internal class WindowsDirectClassifierIdentity(
    private val inspect: (Long) -> WindowsDirectProcessFacts? = ::inspectProcess,
    private val isPinnedImage: (Path) -> Boolean = WindowsDirectClassifierImage::isPinned,
    private val ownsPair: (Int, Long, Int, Long) -> Boolean = WindowsPolicySocksSocketOwnership::isOwnedPair,
) {
    fun register(caller: WindowsPipeCaller, childPid: Long): Ticket {
        caller.requireInteractiveLocal()
        require(childPid > 0 && childPid != caller.processId.toLong()) { "Invalid classifier process identity" }
        val facts = checkNotNull(inspect(childPid)) { "Classifier process identity is unavailable" }
        require(facts.parentPid == caller.processId.toLong()) { "Classifier process has a different parent" }
        require(isPinnedImage(facts.executable)) { "Classifier process image is not the pinned runtime" }
        require(inspect(childPid) == facts) { "Classifier process identity changed" }
        return Ticket(caller, childPid, facts)
    }

    inner class Ticket internal constructor(
        private val owner: WindowsPipeCaller,
        private val childPid: Long,
        private val facts: WindowsDirectProcessFacts,
    ) {
        fun authorize(caller: WindowsPipeCaller, uiPort: Int, childPort: Int): Boolean {
            if (caller != owner || uiPort !in 1..65_535 || childPort !in 1..65_535) return false
            if (inspect(childPid) != facts) return false
            if (!ownsPair(uiPort, owner.processId.toLong(), childPort, childPid)) return false
            return inspect(childPid) == facts
        }
    }

    companion object {
        private fun inspectProcess(pid: Long): WindowsDirectProcessFacts? = runCatching {
            val process = ProcessHandle.of(pid).orElse(null) ?: return@runCatching null
            if (!process.isAlive) return@runCatching null
            val parent = process.parent().orElse(null) ?: return@runCatching null
            val info = process.info()
            val start = info.startInstant().orElse(null) ?: return@runCatching null
            val command = info.command().orElse(null) ?: return@runCatching null
            val path = Path.of(command).toAbsolutePath().normalize()
            WindowsDirectProcessFacts(parent.pid(), start, path)
        }.getOrNull()
    }
}

/** Reads the candidate only as data; neither its path nor its contents are logged. */
internal object WindowsDirectClassifierImage {
    private const val RESOURCE = "/native/singbox/windows-x86_64/sing-box.exe"
    private const val MAX_BYTES = 256L * 1024 * 1024
    private val pinnedDigest: ByteArray by lazy {
        val input = checkNotNull(WindowsDirectClassifierImage::class.java.getResourceAsStream(RESOURCE))
        input.use(::digest)
    }

    fun isPinned(path: Path): Boolean = runCatching {
        if (!path.isAbsolute || !path.fileName.toString().equals("sing-box.exe", ignoreCase = true)) return false
        val security = NativeWindowsNetworkServiceJournalSecurity()
        var current: Path? = path
        while (current != null) {
            security.verifyNotReparsePoint(current)
            current = current.parent
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        val before = Files.readAttributes(
            path, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        )
        val observed = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use(::digest)
        val after = Files.readAttributes(
            path, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        )
        before.fileKey() != null && before.fileKey() == after.fileKey() &&
            before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime() &&
            MessageDigest.isEqual(pinnedDigest, observed)
    }.getOrDefault(false)

    private fun digest(input: InputStream): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= MAX_BYTES) { "Classifier executable exceeds the bound" }
            hash.update(buffer, 0, count)
        }
        require(total > 0) { "Classifier executable is empty" }
        return hash.digest()
    }
}
