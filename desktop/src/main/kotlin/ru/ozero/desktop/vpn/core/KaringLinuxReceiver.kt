package ru.ozero.desktop.vpn.core

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import org.json.JSONObject
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker

/** The receipt identifies the installation, while the token identifies the live UI across restoration. */
internal object KaringLinuxReceiver {
    internal data class Token(
        val executable: Path,
        val device: Long,
        val inode: Long,
        val digest: String,
        val uid: Long,
        val pid: Long,
        val start: String,
        val desktopToken: String,
        val fingerprint: String,
        val unassociated: Boolean = false,
    )

    private var token: Token? = null

    @Synchronized
    fun disconnect(
        expected: DesktopVpnRouteOwner?,
        desktopToken: String,
        executable: Path,
        unassociated: Boolean = false,
        guard: () -> Boolean = { true },
    ): Boolean = runCatching {
        token = null
        if (expected == null || !securePath(executable)) return false
        val fingerprint = receiptFingerprint(expected) ?: return false
        if (fingerprint != fingerprint(executable.parent)) return false
        val uid = uid(Path.of("/proc", ProcessHandle.current().pid().toString()))
        val matching = ProcessHandle.allProcesses().use { processes ->
            processes.map { it.pid() }.filter { pid -> isKaringUi(pid, uid) }.toList()
        }
        if (matching.size != 1) return false
        val pid = matching.single()
        val candidate = Token(
            executable,
            attribute(executable, "dev"),
            attribute(executable, "ino"),
            KaringLinuxExecutable.sha256File(executable), uid, pid, startTime(pid), desktopToken, fingerprint,
            unassociated,
        )
        if (!valid(candidate)) return false
        token = candidate
        launch(candidate, false, guard)
    }.getOrDefault(false)

    @Synchronized
    fun reconnect(
        desktopToken: String,
        unassociated: Boolean = false,
        guard: () -> Boolean = { true },
    ): Boolean = runCatching {
        val candidate = token ?: return false
        if (candidate.desktopToken != desktopToken || candidate.unassociated != unassociated || !valid(candidate)) {
            return false
        }
        launch(candidate, true, guard)
    }.getOrDefault(false)

    @Synchronized
    fun restored(route: DesktopVpnRouteOwner): Boolean = runCatching {
        val candidate = token ?: return false
        valid(candidate) && receiptFingerprint(route) == candidate.fingerprint
    }.getOrDefault(false)

    private fun receiptFingerprint(expected: DesktopVpnRouteOwner): String? {
        return receiptFingerprint(LinuxHelperSessionBroker.karingPreflight(identity = true), expected)
    }

    internal fun receiptFingerprint(receipt: JSONObject, expected: DesktopVpnRouteOwner): String? {
        if (receipt.length() != 4 || receipt.opt("owner") != "karing") return null
        if (receipt.opt("interface") != expected.interfaceName ||
            receipt.opt("interfaceIndex") != expected.interfaceIndex
        ) {
            return null
        }
        return (receipt.opt("installationFingerprint") as? String)?.takeIf { Regex("[0-9a-f]{64}").matches(it) }
    }

    private fun launch(candidate: Token, connect: Boolean, guard: () -> Boolean): Boolean {
        if (!valid(candidate) || !guard()) return false
        val uri = if (connect) "karing://connect?background=true" else "karing://disconnect?background=true"
        return KaringScheme.awaitLaunch(
            ProcessBuilder(candidate.executable.toString(), uri)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start(),
        )
    }

    private fun valid(candidate: Token): Boolean = runCatching {
        if (!securePath(candidate.executable)) return false
        val process = Path.of("/proc", candidate.pid.toString())
        val current = candidate.copy(
            executable = process.resolve("exe").toRealPath(),
            device = attribute(candidate.executable, "dev"),
            inode = attribute(candidate.executable, "ino"),
            digest = KaringLinuxExecutable.sha256File(candidate.executable),
            uid = uid(process),
            start = startTime(candidate.pid),
            fingerprint = fingerprint(candidate.executable.parent),
        )
        sameIdentity(candidate, current)
    }.getOrDefault(false)

    internal fun sameIdentity(expected: Token, current: Token): Boolean = expected == current

    private fun isKaringUi(pid: Long, expectedUid: Long): Boolean = runCatching {
        val proc = Path.of("/proc", pid.toString())
        uid(proc) == expectedUid && proc.resolve("exe").toRealPath().fileName.toString() == "karing"
    }.getOrDefault(false)

    private fun startTime(pid: Long): String {
        val stat = Files.readString(Path.of("/proc", pid.toString(), "stat"))
        return stat.substringAfterLast(')').trim().split(Regex("\\s+"))[19].also { require(it.toLong() > 0) }
    }

    private fun uid(path: Path): Long = attribute(path, "uid")

    private fun attribute(path: Path, name: String): Long =
        (Files.getAttribute(path, "unix:$name", LinkOption.NOFOLLOW_LINKS) as Number).toLong()

    private fun fingerprint(directory: Path): String {
        val material = (
            "${directory}\u0000${attribute(directory, "dev")}\u0000" + attribute(directory, "ino")
            ).toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(material).joinToString("") { "%02x".format(it) }
    }

    private fun securePath(executable: Path): Boolean = runCatching {
        if (!executable.isAbsolute || executable.fileName.toString() != "karing") return false
        if (executable.toRealPath() != executable || !Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        if (!Files.isExecutable(executable)) return false
        var current: Path? = executable
        while (current != null) {
            val uid = attribute(current, "uid")
            val mode = attribute(current, "mode")
            if (uid != 0L || mode and 0x12L != 0L) return false
            current = current.parent
        }
        true
    }.getOrDefault(false)
}
