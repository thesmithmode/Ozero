package ru.ozero.desktop.vpn.core

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

/** Linux association checks and dispatch bound to the verified Karing installation. */
internal object KaringLinuxScheme {
    private fun linuxHandler(): String {
        val output = BoundedProcessOutput.run(
            {
                ProcessBuilder("/usr/bin/xdg-mime", "query", "default", "x-scheme-handler/karing")
                    .redirectErrorStream(true)
                    .start()
            },
            3_000,
            1_025,
        )
        require(output.length < 1_024) { "Karing association result is too large" }
        return output.trim()
    }

    fun send(connect: Boolean, expected: DesktopVpnRouteOwner? = null): Boolean = runCatching {
        val handler = linuxHandler()
        if (handler.isEmpty()) return sendLinuxUnassociated(connect, expected)
        KaringScheme.linux(
            connect,
            queryHandler = { handler },
            readDesktop = { KaringScheme.readDesktop(it) },
            packageReady = { token ->
                KaringLinuxExecutable.resolveLinuxExecutable(token)
                    ?.let { KaringLinuxExecutable.verifiedKaringDeb(it) } == true
            },
            launch = { token, _ ->
                val associationUnchanged = {
                    if (linuxHandler() != "karing.desktop") {
                        false
                    } else {
                        KaringScheme.readDesktop("karing.desktop")?.let {
                            KaringLinuxDesktop.candidate(it)?.token == token
                        } == true
                    }
                }
                if (connect) {
                    KaringLinuxReceiver.reconnect(token, guard = associationUnchanged)
                } else {
                    val executable = KaringLinuxExecutable.resolveLinuxExecutable(token)
                    if (executable == null || !unambiguousLinuxInstallation(executable)) {
                        false
                    } else if (executable == Path.of("/opt/karing/karing") &&
                        !KaringLinuxExecutable.verifiedKaringDeb(executable)
                    ) {
                        false
                    } else {
                        KaringLinuxReceiver.disconnect(expected, token, executable, guard = associationUnchanged)
                    }
                }
            },
        )
    }.getOrDefault(false)

    private fun sendLinuxUnassociated(connect: Boolean, expected: DesktopVpnRouteOwner?): Boolean {
        fun admitted() = KaringLinuxAssociation.admittedCandidate(
            connect, expected, ::linuxHandler, { KaringScheme.readDesktop("karing.desktop") },
            KaringLinuxAssociation::officialUnassociated,
        )
        val candidate = admitted() ?: return false
        val revalidate = {
            admitted() == candidate
        }
        return if (connect) {
            KaringLinuxReceiver.reconnect(candidate.token, unassociated = true, guard = revalidate)
        } else {
            KaringLinuxReceiver.disconnect(
                expected, candidate.token, Path.of("/opt/karing/karing"), unassociated = true, guard = revalidate,
            )
        }
    }

    private fun unambiguousLinuxInstallation(expected: Path): Boolean {
        val home = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
            ?: Path.of(System.getProperty("user.home"), ".local", "share").toString()
        val dirs = System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share"
        return (listOf(home) + dirs.split(':')).asSequence()
            .filter { Path.of(it).isAbsolute }
            .map { Path.of(it, "applications", "karing.desktop") }
            .filter { Files.isRegularFile(it) }
            .all { path ->
                val bytes = Files.newInputStream(path).use { it.readNBytes(65_537) }
                if (bytes.size > 65_536) return@all false
                val content = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                val entry = KaringScheme.DesktopEntry(path.toString(), content)
                val candidate = KaringLinuxDesktop.candidate(entry) ?: return@all false
                KaringLinuxExecutable.resolveLinuxExecutable(candidate.token) == expected
            }
    }
}
