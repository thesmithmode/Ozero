package ru.ozero.desktop.vpn.core

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinReg
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.DesktopVpnRoutes
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.linuxHelperFailureText
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput
import ru.ozero.desktop.vpn.windows.WindowsExternalVpnPreflight

internal fun isKaringOwner(owner: String?): Boolean =
    owner?.lowercase()?.removeSuffix(".exe") in setOf("karing", "karingservice", "karingservices")

internal const val KARING_DISPATCH_FAILURE_MESSAGE =
    "Не удалось отправить команду отключения Karing. Проверьте получателя и ассоциацию karing://. " +
        "Отключите VPN вручную; при старой версии Karing или Ozero обновите приложение."
internal const val KARING_DISCONNECT_TIMEOUT_MESSAGE =
    "Не удалось подтвердить отключение VPN Karing. Проверьте состояние Karing и отключите VPN вручную."

private fun isLocalWindowsPath(path: String): Boolean = Regex("""^[A-Za-z]:[\\/].+""").matches(path)

internal object KaringScheme {
    private const val DISCONNECT = "karing://disconnect?background=true"
    private const val CONNECT = "karing://connect?background=true"
    internal data class DesktopEntry(val path: String, val content: String)

    fun send(connect: Boolean): Boolean = dispatch(
        System.getProperty("os.name"),
        linux = { sendLinux(connect) },
        windows = { sendWindows(connect) },
    )

    internal fun dispatch(osName: String, linux: () -> Boolean, windows: () -> Boolean): Boolean = runCatching {
        when {
            osName.startsWith("Linux", true) -> linux()
            osName.startsWith("Windows", true) -> windows()
            else -> false
        }
    }.getOrDefault(false)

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

    private fun sendLinux(connect: Boolean, expected: DesktopVpnRouteOwner? = null): Boolean = runCatching {
        val handler = linuxHandler()
        if (handler.isEmpty()) return sendLinuxUnassociated(connect, expected)
        linux(
            connect,
            queryHandler = { handler },
            readDesktop = { readDesktop(it) },
            packageReady = { token ->
                KaringLinuxExecutable.resolveLinuxExecutable(token)
                    ?.let { KaringLinuxExecutable.verifiedKaringDeb(it) } == true
            },
            launch = { token, _ ->
                val associationUnchanged = {
                    linuxHandler() == "karing.desktop" && readDesktop("karing.desktop")?.let {
                        KaringLinuxDesktop.candidate(it)?.token == token
                    } == true
                }
                if (connect) {
                    KaringLinuxReceiver.reconnect(token, guard = associationUnchanged)
                } else {
                    val executable = KaringLinuxExecutable.resolveLinuxExecutable(token)
                    executable != null &&
                        unambiguousLinuxInstallation(executable) &&
                        (executable != Path.of("/opt/karing/karing") ||
                            KaringLinuxExecutable.verifiedKaringDeb(executable)) &&
                        KaringLinuxReceiver.disconnect(expected, token, executable, guard = associationUnchanged)
                }
            },
        )
    }.getOrDefault(false)

    private fun sendLinuxUnassociated(connect: Boolean, expected: DesktopVpnRouteOwner?): Boolean {
        fun admitted() = KaringLinuxAssociation.admittedCandidate(
            connect, expected, ::linuxHandler, { readDesktop("karing.desktop") },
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

    internal fun sendVerified(connect: Boolean, expected: DesktopVpnRouteOwner?): Boolean = dispatch(
        System.getProperty("os.name"),
        linux = { sendLinux(connect, expected) },
        windows = { sendWindows(connect) },
    )

    private fun sendWindows(connect: Boolean): Boolean = windows(
        connect,
        choice = ::windowsChoice,
        command = { progId ->
            Advapi32Util.registryGetStringValue(
                WinReg.HKEY_CLASSES_ROOT,
                """$progId\shell\open\command""",
                "",
            )
        },
        fileExists = { Files.isRegularFile(Path.of(it)) },
        running = ::windowsRunning,
        launch = { executable, uri ->
            Shell32.INSTANCE.ShellExecute(null, "open", executable, uri, null, 4).toLong()
        },
    )

    internal fun linux(
        connect: Boolean,
        queryHandler: () -> String,
        readDesktop: (String) -> DesktopEntry?,
        ready: (String) -> Boolean = { true },
        packageReady: (String) -> Boolean = { true },
        launch: (String, String) -> Boolean,
    ): Boolean {
        return runCatching {
            val handler = queryHandler().trim()
            if (handler != "karing.desktop") return false
            val desktop = readDesktop(handler) ?: return false
            val candidate = KaringLinuxDesktop.candidate(desktop) ?: return false
            if (!ready(candidate.token) || (candidate.packageProof && !packageReady(candidate.token))) return false
            launch(candidate.token, if (connect) CONNECT else DISCONNECT)
        }.getOrDefault(false)
    }

    internal fun readDesktop(
        handler: String,
        dataHome: String? = System.getenv("XDG_DATA_HOME"),
        dataDirs: String? = System.getenv("XDG_DATA_DIRS"),
        userHome: String? = System.getProperty("user.home"),
    ): DesktopEntry? {
        if (handler != "karing.desktop") return null
        val home = dataHome?.takeIf { it.isNotBlank() }
            ?: Path.of(userHome, ".local", "share").toString()
        val dirs = dataDirs?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share"
        val desktop = (listOf(home) + dirs.split(':')).asSequence()
            .filter { Path.of(it).isAbsolute }
            .map { Path.of(it, "applications", handler) }
            .firstOrNull { Files.isRegularFile(it) } ?: return null
        val bytes = Files.newInputStream(desktop).use { it.readNBytes(65_537) }
        require(bytes.size <= 65_536) { "Karing desktop entry exceeds the size limit" }
        val content = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        require('\u0000' !in content) { "Karing desktop entry is invalid" }
        return DesktopEntry(desktop.toString(), content)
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
                val candidate = KaringLinuxDesktop.candidate(DesktopEntry(path.toString(), content)) ?: return@all false
                KaringLinuxExecutable.resolveLinuxExecutable(candidate.token) == expected
            }
    }

    internal fun awaitLaunch(process: Process): Boolean {
        // A launcher may already have delivered the URI before its wait times out.
        // Treat that outcome as possibly dispatched so the caller observes routes
        // and can restore Karing if the handover is cancelled or fails.
        val completed = try {
            process.waitFor(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            process.destroy()
            Thread.currentThread().interrupt()
            return true
        }
        if (!completed) {
            process.destroy()
            java.util.logging.Logger.getLogger("KaringHandover")
                .warning(
                    "Проверка запуска Karing превысила время ожидания. " +
                        "Проверьте состояние Karing и ассоциацию karing://.",
                )
            return true
        }
        return process.exitValue() == 0
    }

    private fun windowsChoice(scheme: String): String? {
        val choiceKey = """Software\Microsoft\Windows\Shell\Associations\UrlAssociations\$scheme\UserChoice"""
        return if (Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, choiceKey)) {
            Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, choiceKey, "ProgId")
        } else {
            null
        }
    }

    internal fun matchesWindowsProcess(expected: Path, command: () -> String?): Boolean = runCatching {
        val path = command() ?: return@runCatching false
        isLocalWindowsPath(path) && Path.of(path).toAbsolutePath().normalize() == expected
    }.getOrDefault(false)

    private fun windowsRunning(executable: String): Boolean = ProcessHandle.allProcesses().use { processes ->
        val expected = Path.of(executable).toAbsolutePath().normalize()
        processes.anyMatch { process ->
            matchesWindowsProcess(expected) { process.info().command().orElse(null) }
        }
    }

    internal fun windows(
        connect: Boolean,
        choice: (String) -> String?,
        command: (String) -> String,
        fileExists: (String) -> Boolean,
        running: (String) -> Boolean,
        launch: (String, String) -> Long,
    ): Boolean {
        return runCatching {
            val executable = windowsExecutable(choice, command, fileExists, running) ?: return false
            // Karing forwards the URI argument to its running instance. Never invoke the URL handler.
            launch(executable, if (connect) CONNECT else DISCONNECT) > 32
        }.getOrDefault(false)
    }

    private fun windowsExecutable(
        choice: (String) -> String?,
        command: (String) -> String,
        fileExists: (String) -> Boolean,
        running: (String) -> Boolean,
    ): String? = sequenceOf("karing", "clash").mapNotNull { scheme ->
        runCatching candidate@{
            val progId = choice(scheme) ?: scheme
            if (!Regex("[A-Za-z0-9._-]+").matches(progId)) return@candidate null
            val path = Regex("""^\s*(?:"([^"]+)"|([^\s"]+))(?:\s|$)""").find(command(progId))
                ?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: return@candidate null
            path.takeIf {
                isLocalWindowsPath(it) &&
                    it.substringAfterLast('\\').substringAfterLast('/').equals("karing.exe", true) &&
                    fileExists(it) &&
                    running(it)
            }
        }.getOrNull()
    }.firstOrNull()

    fun windowsReady(): Boolean = windowsReady(
        ::windowsChoice,
        { progId ->
            Advapi32Util.registryGetStringValue(WinReg.HKEY_CLASSES_ROOT, """$progId\shell\open\command""", "")
        },
        { Files.isRegularFile(Path.of(it)) },
        ::windowsRunning,
    )

    internal fun windowsReady(
        choice: (String) -> String?,
        command: (String) -> String,
        fileExists: (String) -> Boolean,
        running: (String) -> Boolean,
    ): Boolean = runCatching {
        windowsExecutable(choice, command, fileExists, running) != null
    }.getOrDefault(false)
}

internal object KaringLinuxDesktop {
    data class Candidate(val token: String, val packageProof: Boolean)

    fun candidate(desktop: KaringScheme.DesktopEntry): Candidate? {
        val fields = fields(desktop.content) ?: return null
        if (fields["Type"] != "Application") return null
        if (fields["Hidden"]?.equals("true", true) == true) return null
        if (fields["DBusActivatable"]?.equals("true", true) == true) return null
        val mime = fields["MimeType"]
        val packageProof = mime == null
        if (packageProof && desktop.path != "/usr/share/applications/karing.desktop") return null
        if (mime != null && "x-scheme-handler/karing" !in mime.split(';')) return null
        val token = fields["Exec"]?.let(::executable) ?: return null
        return Candidate(token, packageProof)
    }

    private fun fields(content: String): Map<String, String>? {
        var inEntry = false
        var foundEntry = false
        val fields = mutableMapOf<String, String>()
        for (line in content.lineSequence().map { it.trim() }) {
            if (line.startsWith("[")) {
                inEntry = line == "[Desktop Entry]"
                if (inEntry && foundEntry) return null
                if (inEntry) foundEntry = true
            } else if (inEntry && !line.startsWith("#") && '=' in line) {
                val key = line.substringBefore('=')
                if (fields.put(key, line.substringAfter('=')) != null) return null
            }
        }
        return fields
    }

    private fun executable(value: String): String? {
        // Only a single executable and a URI field code are supported.
        val match = Regex("""^(?:"([^"\\]+)"|([^\\\s"']+))\s+%[uU]$""").matchEntire(value.trim())
            ?: return null
        val token = match.groupValues[1].ifEmpty { match.groupValues[2] }
        return token.takeIf { it == "karing" || (it.startsWith("/") && it.substringAfterLast('/') == "karing") }
    }
}

internal object KaringLinuxExecutable {
    fun linuxExecutableReady(token: String): Boolean {
        val executable = resolveLinuxExecutable(token) ?: return false
        return ProcessHandle.allProcesses().use { processes ->
            processes.anyMatch { process ->
                val info = process.info()
                matchesLinuxProcess(executable, info.user().orElse(null), info.command().orElse(null))
            }
        }
    }

    internal fun matchesLinuxProcess(
        executable: Path,
        user: String?,
        command: String?,
        currentUser: String = System.getProperty("user.name"),
    ): Boolean = user == currentUser &&
        command != null &&
        runCatching { Path.of(command).toRealPath() == executable }.getOrDefault(false)

    internal fun resolveLinuxExecutable(token: String, path: String? = System.getenv("PATH")): Path? {
        val candidates = if (token.startsWith("/")) {
            sequenceOf(Path.of(token))
        } else {
            path.orEmpty().split(':').asSequence()
                .filter { it.startsWith("/") }
                .map { Path.of(it, token) }
        }
        return candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }?.toRealPath()
    }

    internal fun verifiedKaringDeb(
        executable: Path,
        regularFile: (Path) -> Boolean = { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) },
        query: (List<String>) -> String = ::linuxPackageQuery,
        secureFile: (Path) -> Boolean = ::secureKaringPackageFile,
        legacyNobody: (Path) -> Boolean = {
            (Files.getAttribute(it, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int) == 65534
        },
        sha256: (Path) -> String = ::sha256File,
    ): Boolean {
        if (executable != Path.of("/opt/karing/karing") || !regularFile(executable)) {
            return false
        }
        val metadata = query(
            listOf("/usr/bin/dpkg-query", "-W", "-f=\${Status}\\n\${Version}\\n\${Architecture}\\n", "karing"),
        )
        val fields = metadata.lines()
        if (fields.firstOrNull() != "install ok installed" || fields.getOrNull(2) != "amd64") return false
        val owner = query(listOf("/usr/bin/dpkg-query", "-S", executable.toString())).trim()
        if (owner != "karing: $executable") return false
        if (!secureFile(executable)) return false
        if (legacyNobody(executable)) {
            return fields.getOrNull(1) == "1.2.28+3100" &&
                sha256(executable) == "88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6"
        }
        val verification = query(listOf("/usr/bin/dpkg", "--verify", "karing"))
        return verification.isEmpty()
    }

    private fun secureKaringPackageFile(executable: Path): Boolean = runCatching {
        val permissions = Files.getPosixFilePermissions(executable, LinkOption.NOFOLLOW_LINKS)
        val ownerUid = Files.getAttribute(executable, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
        val ownerGid = Files.getAttribute(executable, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int
        val directory = executable.parent
        val directoryPermissions = Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
        val directoryUid = Files.getAttribute(directory, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
        val directoryGid = Files.getAttribute(directory, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int
        val unsafe = setOf("GROUP_WRITE", "OTHERS_WRITE")
        val rootOwned = ownerUid == 0 && ownerGid == 0
        val legacyOwned = ownerUid == 65534 && ownerGid == 65534
        (rootOwned || legacyOwned) &&
            directoryUid == 0 &&
            directoryGid == 0 &&
            !Files.isSymbolicLink(directory) &&
            permissions.none { it.name in unsafe } &&
            directoryPermissions.none { it.name in unsafe }
    }.getOrDefault(false)

    internal fun linuxPackageQuery(command: List<String>): String = BoundedProcessOutput.run(
        { ProcessBuilder(command).redirectErrorStream(true).start() },
        3_000,
        1_024,
    )

    internal fun sha256File(executable: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(executable).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

internal enum class KaringRestoreResult { SKIPPED, RESTORED, FAILED }

internal class KaringCancellationRegistry {
    class Attempt(val engineId: String) {
        val cancelled = AtomicBoolean(false)
    }

    private var current: Attempt? = null

    @Synchronized
    fun register(attempt: Attempt): Boolean {
        if (current != null && current !== attempt) return false
        current = attempt
        return true
    }

    @Synchronized
    fun release(attempt: Attempt) {
        if (current === attempt) current = null
    }

    @Synchronized
    fun cancel(engineId: String): Boolean {
        val attempt = current?.takeIf { it.engineId == engineId } ?: return false
        return attempt.cancelled.compareAndSet(false, true)
    }

    @Synchronized
    fun cancelCurrent(): Boolean {
        val attempt = current ?: return false
        return attempt.cancelled.compareAndSet(false, true)
    }
}

private val karingCancellation = KaringCancellationRegistry()

internal fun cancelKaringHandover(engineId: String): Boolean = karingCancellation.cancel(engineId)
internal fun cancelCurrentKaringHandover(): Boolean = karingCancellation.cancelCurrent()

private data class LinuxPreflightResult(
    val route: DesktopVpnRouteOwner? = null,
    val failure: DesktopEngineStartOutcome.Failed? = null,
)

private fun DesktopVpnRouteOwner.matchesLinuxInterface(verified: DesktopVpnRouteOwner?): Boolean =
    verified != null &&
        interfaceName == verified.interfaceName &&
        interfaceIndex != null &&
        interfaceIndex > 0 &&
        interfaceIndex == verified.interfaceIndex

private fun selectExpectedRoute(
    localRoutes: Set<DesktopVpnRouteOwner>?,
    expectedRoute: DesktopVpnRouteOwner?,
): DesktopVpnRouteOwner? {
    if (expectedRoute == null) return localRoutes?.singleOrNull()
    return localRoutes?.filter { it.interfaceName == expectedRoute.interfaceName }
        ?.singleOrNull()?.takeIf { it == expectedRoute }
}

private fun inspectKaringLocalRoutes(snapshot: () -> Set<DesktopVpnRouteOwner>?): Set<DesktopVpnRouteOwner>? = try {
    snapshot()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun canAutomaticallyHandoverKaring(
    failure: DesktopEngineStartOutcome.Failed,
    consent: Boolean,
    systemVpn: Boolean,
): Boolean =
    consent &&
        systemVpn &&
        failure.cleanupComplete &&
        failure.errorCode == "ROUTE_CONFLICT" &&
        isKaringOwner(failure.conflictOwner) &&
        failure.conflictInterface != null

private fun karingRouteConflict(route: DesktopVpnRouteOwner) = DesktopEngineStartOutcome.Failed(
    cleanupComplete = true,
    message = "Обнаружен активный VPN Karing.",
    errorCode = "ROUTE_CONFLICT",
    conflictInterface = route.interfaceName,
    conflictOwner = "karing",
)

internal class KaringHandover(
    private val linuxPreflight: (() -> DesktopVpnRouteOwner?)?,
    private val snapshot: () -> Set<DesktopVpnRouteOwner>?,
    private val send: (Boolean) -> Boolean,
    private val windows: () -> Boolean,
    private val windowsOwnerVerified: () -> Boolean = { false },
    private val pause: suspend () -> Unit = { delay(1_000) },
    private val restorePause: suspend () -> Unit = { delay(1_000) },
    private val windowsExternalProbe: (() -> Set<DesktopVpnRouteOwner>)? = null,
    private val sendVerified: ((Boolean, DesktopVpnRouteOwner?) -> Boolean)? = null,
    private val verifyRestored: ((DesktopVpnRouteOwner) -> Boolean)? = null,
) {
    constructor(
        snapshot: () -> Set<DesktopVpnRouteOwner>?,
        send: (Boolean) -> Boolean,
        windows: () -> Boolean,
        pause: suspend () -> Unit = { delay(1_000) },
    ) : this(null, snapshot, send, windows, pause = pause)

    private val owner = AtomicReference<Job?>(null)

    // Reserve ownership while restoration is in progress, even after the caller claims it.
    private val restoringOwner = Job()

    suspend fun start(
        consent: Boolean,
        systemVpn: Boolean,
        isCancelled: () -> Boolean = { false },
        onRestoreFailed: () -> Unit = {},
        onWaiting: () -> Boolean = { true },
        onStarting: () -> Unit = {},
        onHandoverReleased: () -> Unit = {},
        validateBeforeHandover: () -> String? = { null },
        prepareBeforeHandover: (suspend () -> DesktopEngineStartOutcome?)? = null,
        expectedRoute: DesktopVpnRouteOwner? = null,
        retryCancelledWithoutStart: () -> Boolean = { false },
        onRestoreResult: (KaringRestoreResult) -> Unit = {},
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        startGuard(isCancelled)?.let { return it }
        var preflightRoutes: Set<DesktopVpnRouteOwner>? = null
        var preflightOwner: DesktopVpnRouteOwner? = null
        val preflight = preparePreflight(consent, systemVpn, isCancelled, expectedRoute) { routes, selected ->
            preflightRoutes = routes.toSet()
            preflightOwner = selected
        }
        if (expectedRoute != null && preflightOwner != expectedRoute) {
            return DesktopEngineStartOutcome.Failed(
                true, "VPN изменился во время подготовки подключения.", errorCode = "ROUTING_POLICY_UNVERIFIED",
            )
        }
        val initial = preflight ?: run {
            onStarting()
            if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
            start()
        }
        val failure = initial as? DesktopEngineStartOutcome.Failed ?: return initial
        // A startup conflict can report a process name even when the helper could not prove ownership.
        val unverifiedLinuxOwner = !windows() && linuxPreflight != null && preflight == null
        if (!canAutomaticallyHandoverKaring(failure, consent, systemVpn) || unverifiedLinuxOwner) return initial
        handoverPreparationFailure(onWaiting, isCancelled, validateBeforeHandover, prepareBeforeHandover)
            ?.let { return it }
        return performHandover(
            failure, preflightRoutes, preflightOwner, isCancelled, onRestoreFailed, onStarting,
            onHandoverReleased, validateBeforeHandover, retryCancelledWithoutStart, onRestoreResult, start,
        )
    }

    private suspend fun handoverPreparationFailure(
        onWaiting: () -> Boolean,
        isCancelled: () -> Boolean,
        validateBeforeHandover: () -> String?,
        prepareBeforeHandover: (suspend () -> DesktopEngineStartOutcome?)?,
    ): DesktopEngineStartOutcome? {
        if (!onWaiting() || isCancelled()) return DesktopEngineStartOutcome.Cancelled
        val validationFailure = validateBeforeHandover()
        val blocked = when {
            validationFailure != null -> DesktopEngineStartOutcome.Failed(true, validationFailure)
            isCancelled() -> DesktopEngineStartOutcome.Cancelled
            else -> null
        }
        if (blocked != null) return blocked
        if (prepareBeforeHandover != null) {
            prepareBeforeHandover()?.let { return it }
            if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
            validateBeforeHandover()?.let { return DesktopEngineStartOutcome.Failed(true, it) }
        }
        return null
    }

    private fun startGuard(isCancelled: () -> Boolean): DesktopEngineStartOutcome? = when {
        owner.get() != null -> DesktopEngineStartOutcome.Rejected
        isCancelled() -> DesktopEngineStartOutcome.Cancelled
        else -> null
    }

    private suspend fun preparePreflight(
        consent: Boolean,
        systemVpn: Boolean,
        isCancelled: () -> Boolean,
        expectedRoute: DesktopVpnRouteOwner?,
        onObserved: (Set<DesktopVpnRouteOwner>, DesktopVpnRouteOwner?) -> Unit,
    ): DesktopEngineStartOutcome? {
        inspectWindowsPreflightFailure(systemVpn, onObserved)?.let { return it }
        val linuxPreflight = inspectLinuxPreflightRoute(consent, systemVpn, expectedRoute, onObserved)
        linuxPreflight.failure?.let { return it }
        if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
        return selectedHandoverRoute(consent, systemVpn, linuxPreflight.route, onObserved)
    }

    private suspend fun inspectWindowsPreflightFailure(
        systemVpn: Boolean,
        onObserved: (Set<DesktopVpnRouteOwner>, DesktopVpnRouteOwner?) -> Unit,
    ): DesktopEngineStartOutcome.Failed? {
        if (!systemVpn || !windows() || windowsExternalProbe == null) return null
        val externalFailure = inspectWindowsExternalRoutes() ?: return null
        if (!isKaringOwner(externalFailure.conflictOwner)) return externalFailure
        val observed = withContext(Dispatchers.IO) { inspectKaringLocalRoutes(snapshot) }
        val candidate = observed?.singleOrNull()
        val selected = candidate?.takeIf {
            it.interfaceName.equals(externalFailure.conflictInterface, true) &&
                it.interfaceIndex != null &&
                isVerifiedKaring(it)
        }
        if (observed == null || selected == null) {
            return externalFailure.copy(conflictOwner = null, handoverManager = "manual")
        }
        onObserved(observed, selected)
        return externalFailure
    }

    private suspend fun inspectLinuxPreflightRoute(
        consent: Boolean,
        systemVpn: Boolean,
        expectedRoute: DesktopVpnRouteOwner?,
        onObserved: (Set<DesktopVpnRouteOwner>, DesktopVpnRouteOwner?) -> Unit,
    ): LinuxPreflightResult {
        if (!consent || !systemVpn) return LinuxPreflightResult()
        if (windows() || linuxPreflight == null) return LinuxPreflightResult()
        return try {
            withContext(Dispatchers.IO) {
                // This unprivileged snapshot is an optional handover hint, not
                // the authoritative routing admission. Unknown or ambiguous
                // observations never authorize an automatic disconnect.
                val localRoutes = inspectKaringLocalRoutes(snapshot)
                val selected = selectExpectedRoute(localRoutes, expectedRoute)
                if (localRoutes != null) onObserved(localRoutes, selected)
                if (selected == null) return@withContext LinuxPreflightResult()
                val verified = linuxPreflight.invoke()
                if (verified != null && !selected.matchesLinuxInterface(verified)) {
                    // A later startup conflict cannot renew consent for a changed interface.
                    return@withContext LinuxPreflightResult(
                        failure = DesktopEngineStartOutcome.Failed(
                            true, "VPN изменился во время подготовки подключения.",
                            errorCode = "ROUTE_CONFLICT",
                            conflictInterface = selected.interfaceName,
                            handoverManager = "manual",
                        ),
                    )
                }
                LinuxPreflightResult(route = verified)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LinuxPreflightResult(failure = preflightFailure(failure))
        }
    }

    private suspend fun selectedHandoverRoute(
        consent: Boolean,
        systemVpn: Boolean,
        verifiedLinuxRoute: DesktopVpnRouteOwner?,
        onObserved: (Set<DesktopVpnRouteOwner>, DesktopVpnRouteOwner?) -> Unit,
    ): DesktopEngineStartOutcome? {
        if (!consent || !systemVpn) return null
        val route = if (windows()) {
            routes()?.let { observed ->
                observed.singleOrNull().also { onObserved(observed, it) }?.takeIf { isVerifiedKaring(it) }
            }
        } else {
            verifiedLinuxRoute
        }
        return route?.let(::karingRouteConflict)
    }

    private suspend fun inspectWindowsExternalRoutes(): DesktopEngineStartOutcome.Failed? {
        val routes = try {
            withContext(Dispatchers.IO) { checkNotNull(windowsExternalProbe).invoke() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return DesktopEngineStartOutcome.Failed(
                true,
                "Не удалось проверить активные VPN-адаптеры Windows. Повторите подключение.",
                errorCode = "ROUTING_POLICY_UNVERIFIED",
            )
        }
        for (route in routes.sortedWith(compareBy({ it.interfaceIndex }, { it.interfaceName }))) {
            val verifiedKaring = try {
                isVerifiedKaring(route)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (verifiedKaring) {
                val handled = withContext(Dispatchers.IO) {
                    inspectKaringLocalRoutes(snapshot)?.filter {
                        it.interfaceName == route.interfaceName && it.interfaceIndex == route.interfaceIndex
                    }?.singleOrNull()
                }
                if (handled == route) {
                    return DesktopEngineStartOutcome.Failed(
                        cleanupComplete = true,
                        message = "Обнаружен активный VPN Karing.",
                        errorCode = "ROUTE_CONFLICT",
                        conflictInterface = route.interfaceName,
                        conflictOwner = "karing",
                        conflictAdapterDescription = route.displayName,
                    )
                }
            }
            return DesktopEngineStartOutcome.Failed(
                cleanupComplete = true,
                message = "Отключите конфликтующий VPN в его приложении и повторите подключение.",
                errorCode = "ROUTE_CONFLICT",
                conflictInterface = route.interfaceName,
                handoverManager = "manual",
                conflictAdapterDescription = route.displayName,
            )
        }
        return null
    }

    private suspend fun validateConflict(
        failure: DesktopEngineStartOutcome.Failed,
        preflightRoutes: Set<DesktopVpnRouteOwner>?,
        preflightOwner: DesktopVpnRouteOwner?,
    ): DesktopEngineStartOutcome.Failed? {
        val verified = if (!windows() && linuxPreflight != null) {
            try {
                withContext(Dispatchers.IO) { linuxPreflight.invoke() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return preflightFailure(failure)
            }
        } else {
            null
        }
        if (windows() && (preflightOwner == null || !isVerifiedKaring(preflightOwner))) return failure
        val observed = routes() ?: return failure
        // Authorization covers the exact observed topology, including other tunnels.
        if (preflightRoutes != null && observed != preflightRoutes) return failure
        val route = if (preflightOwner != null) {
            observed.filter { it.interfaceName == preflightOwner.interfaceName }
                .singleOrNull()?.takeIf { it == preflightOwner }
        } else {
            observed.singleOrNull()
        } ?: return failure
        if (!route.interfaceName.equals(failure.conflictInterface, true) ||
            (preflightRoutes != null && route != preflightOwner)
        ) {
            return failure
        }
        if (!windows() && linuxPreflight != null && !route.matchesLinuxInterface(verified)) return failure
        return null
    }

    private class HandoverProgress {
        var dispatched = false
        var retryInvoked = false
        var retryResult: DesktopEngineStartOutcome? = null
    }

    private suspend fun performHandover(
        failure: DesktopEngineStartOutcome.Failed,
        preflightRoutes: Set<DesktopVpnRouteOwner>?,
        preflightOwner: DesktopVpnRouteOwner?,
        isCancelled: () -> Boolean,
        onRestoreFailed: () -> Unit,
        onStarting: () -> Unit,
        onHandoverReleased: () -> Unit,
        validateBeforeHandover: () -> String?,
        retryCancelledWithoutStart: () -> Boolean,
        onRestoreResult: (KaringRestoreResult) -> Unit,
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        val job = currentCoroutineContext()[Job] ?: return failure
        if (!owner.compareAndSet(null, job)) return failure
        val progress = HandoverProgress()
        try {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
            // Verify on the dispatch thread after acquiring ownership. The IO queue can
            // otherwise delay a previously verified disconnect until the owner changes.
            val invalid = withContext(Dispatchers.IO) {
                val changed = validateConflict(failure, preflightRoutes, preflightOwner)
                if (changed == null && !isCancelled() && job.isActive) {
                    withContext(NonCancellable) {
                        if (!isCancelled() && job.isActive) {
                            progress.dispatched = sendVerified?.invoke(false, preflightOwner) ?: send(false)
                        }
                    }
                }
                changed
            }
            currentCoroutineContext().ensureActive()
            if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
            if (invalid != null) return invalid
            if (!progress.dispatched) {
                return failure.copy(
                    message = KARING_DISPATCH_FAILURE_MESSAGE,
                )
            }
            return awaitDisconnectAndRetry(
                failure, progress, isCancelled, onStarting, onHandoverReleased, validateBeforeHandover, start,
            )
        } finally {
            releaseHandover(job, progress, failure, onRestoreFailed, retryCancelledWithoutStart, onRestoreResult)
        }
    }

    private suspend fun awaitDisconnectAndRetry(
        failure: DesktopEngineStartOutcome.Failed,
        progress: HandoverProgress,
        isCancelled: () -> Boolean,
        onStarting: () -> Unit,
        onHandoverReleased: () -> Unit,
        validateBeforeHandover: () -> String?,
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        var emptyObservations = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        val timeout = failure.copy(
            message = KARING_DISCONNECT_TIMEOUT_MESSAGE,
        )
        repeat(13) { attempt ->
            if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
            if (System.nanoTime() >= deadline) return timeout
            val observed = routes()
            emptyObservations = if (observed != null && observed.isEmpty()) emptyObservations + 1 else 0
            if (emptyObservations >= 2) {
                currentCoroutineContext().ensureActive()
                if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
                validateBeforeHandover()?.let { return DesktopEngineStartOutcome.Failed(true, it) }
                onHandoverReleased()
                onStarting()
                if (isCancelled()) return DesktopEngineStartOutcome.Cancelled
                progress.retryInvoked = true
                progress.retryResult = start()
                return checkNotNull(progress.retryResult)
            }
            if (attempt < 12) pause()
        }
        return timeout
    }

    private suspend fun releaseHandover(
        job: Job,
        progress: HandoverProgress,
        failure: DesktopEngineStartOutcome.Failed,
        onRestoreFailed: () -> Unit,
        retryCancelledWithoutStart: () -> Boolean,
        onRestoreResult: (KaringRestoreResult) -> Unit,
    ) {
        if (progress.retryResult == DesktopEngineStartOutcome.Started) return
        if (!progress.dispatched) {
            owner.compareAndSet(job, null)
            return
        }
        val cleaned = !progress.retryInvoked ||
            (progress.retryResult as? DesktopEngineStartOutcome.Failed)?.cleanupComplete == true ||
            (progress.retryResult == DesktopEngineStartOutcome.Cancelled && retryCancelledWithoutStart())
        val pending = failure.conflictInterface.takeIf { !progress.retryInvoked }
        val restored = finishOwned(job, false, cleaned, pending)
        try {
            onRestoreResult(restored)
        } catch (_: Exception) {
            // Diagnostics must not alter cleanup or the original outcome.
        }
        if (restored == KaringRestoreResult.FAILED) onRestoreFailed()
    }

    suspend fun finish(success: Boolean, cleanupComplete: Boolean): KaringRestoreResult {
        val job = currentCoroutineContext()[Job] ?: return KaringRestoreResult.SKIPPED
        return finishOwned(job, success, cleanupComplete)
    }

    private suspend fun finishOwned(
        job: Job,
        success: Boolean,
        cleanupComplete: Boolean,
        pendingDisconnect: String? = null,
    ): KaringRestoreResult {
        if (!owner.compareAndSet(job, restoringOwner)) return KaringRestoreResult.SKIPPED
        try {
            if (success || !cleanupComplete) return KaringRestoreResult.SKIPPED
            return withContext(NonCancellable + Dispatchers.IO) {
                // Cleanup must survive cancellation of the startup. Its own timeout still
                // cancels suspended waits if route inspection or recovery takes too long.
                try {
                    withTimeoutOrNull(24_000) { restoreRoutes(pendingDisconnect) } ?: restoreFailed()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    restoreFailed()
                }
            }
        } finally {
            owner.compareAndSet(restoringOwner, null)
        }
    }

    private suspend fun restoreRoutes(pendingDisconnect: String?): KaringRestoreResult {
        var observed = snapshot()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        var remaining = 12
        while (remaining-- > 0) {
            val route = observed?.singleOrNull() ?: break
            if (pendingDisconnect == null || !route.interfaceName.equals(pendingDisconnect, true)) break
            if (!isRestorableKaring(route)) break
            if (System.nanoTime() >= deadline) break
            restorePause()
            observed = snapshot()
        }
        // Unknown ownership after a disconnect permits neither a blind reconnect nor an Auto fallback.
        if (observed == null) return restoreFailed()
        if (observed.isNotEmpty()) return KaringRestoreResult.SKIPPED
        if (!send(true)) return restoreFailed()

        // The scheme handler acknowledges delivery only. Observe the route without
        // sending another command, and stop if ownership becomes ambiguous.
        val restoreDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        repeat(13) { attempt ->
            val routes = snapshot() ?: return restoreFailed()
            if (routes.isNotEmpty()) {
                val route = routes.singleOrNull()
                return if (route != null && isRestorableKaring(route)) {
                    KaringRestoreResult.RESTORED
                } else {
                    restoreFailed()
                }
            }
            if (attempt == 12 || System.nanoTime() >= restoreDeadline) return restoreFailed()
            restorePause()
        }
        return restoreFailed()
    }

    private fun restoreFailed(): KaringRestoreResult {
        java.util.logging.Logger.getLogger("KaringHandover")
            .warning(
                "Не удалось подтвердить восстановление Karing. " +
                    "Проверьте состояние Karing и ассоциацию karing://.",
            )
        return KaringRestoreResult.FAILED
    }

    private suspend fun isRestorableKaring(route: DesktopVpnRouteOwner): Boolean = try {
        if (windows()) {
            isVerifiedKaring(route)
        } else if (linuxPreflight != null) {
            route.matchesLinuxInterface(linuxPreflight.invoke()) && (verifyRestored?.invoke(route) ?: true)
        } else {
            isVerifiedKaring(route)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun preflightFailure(failure: Exception): DesktopEngineStartOutcome.Failed {
        val code = (failure as? LinuxHelperBrokerException)?.errorCode
        val message = if (code != null && code in linuxLocalAuthorizationErrorCodes) {
            linuxHelperFailureText(code, JSONObject())
        } else {
            "Не удалось проверить маршруты VPN."
        }
        return DesktopEngineStartOutcome.Failed(true, message, errorCode = "ROUTING_POLICY_UNVERIFIED")
    }

    private suspend fun routes(): Set<DesktopVpnRouteOwner>? = withContext(Dispatchers.IO) { snapshot() }

    private val karingAdapterName = Regex("""\bkaring\b""", RegexOption.IGNORE_CASE)

    private suspend fun isVerifiedKaring(route: DesktopVpnRouteOwner): Boolean =
        if (windows()) {
            karingAdapterName.containsMatchIn(route.interfaceName) &&
                karingAdapterName.containsMatchIn(route.displayName) &&
                withContext(Dispatchers.IO) { windowsOwnerVerified() }
        } else {
            isKaringOwner(route.displayName)
        }
}

internal fun parseKaringPreflight(result: JSONObject): DesktopVpnRouteOwner? {
    if (result.length() == 0) return null
    require(result.length() == 3 && result.getString("owner") == "karing")
    val name = result.getString("interface")
    require(Regex("[A-Za-z0-9_.-]{1,15}").matches(name))
    val index = result.get("interfaceIndex")
    require(index is Int && index > 0)
    return DesktopVpnRouteOwner(name, "karing", index)
}

internal val defaultKaringHandover = KaringHandover(
    snapshot = DesktopVpnRoutes::preflightSnapshot,
    send = KaringScheme::send,
    sendVerified = KaringScheme::sendVerified,
    verifyRestored = if (System.getProperty("os.name").startsWith("Linux", true)) {
        KaringLinuxReceiver::restored
    } else {
        null
    },
    windows = { System.getProperty("os.name").startsWith("Windows", true) },
    windowsOwnerVerified = KaringScheme::windowsReady,
    windowsExternalProbe = WindowsExternalVpnPreflight::snapshot,
    linuxPreflight = if (System.getProperty("os.name").startsWith("Linux", true)) {
        { parseKaringPreflight(LinuxHelperSessionBroker.karingPreflight()) }
    } else {
        null
    },
)

internal suspend fun startWithKaringHandover(
    consent: Boolean,
    systemVpn: Boolean = false,
    engineId: String,
    isCancelled: () -> Boolean = { false },
    onRestoreFailed: () -> Unit = {},
    handover: KaringHandover = defaultKaringHandover,
    onHandoverReleased: () -> Unit = {},
    validateBeforeHandover: () -> String? = { null },
    prepareBeforeHandover: (suspend () -> DesktopEngineStartOutcome?)? = null,
    expectedRoute: DesktopVpnRouteOwner? = null,
    retryCancelledWithoutStart: () -> Boolean = { false },
    onRestoreResult: (KaringRestoreResult) -> Unit = {},
    start: suspend () -> DesktopEngineStartOutcome,
): DesktopEngineStartOutcome {
    val attempt = KaringCancellationRegistry.Attempt(engineId)
    if (consent && systemVpn && !karingCancellation.register(attempt)) return DesktopEngineStartOutcome.Rejected
    return try {
        handover.start(
            consent, systemVpn,
            isCancelled = { attempt.cancelled.get() || isCancelled() },
            onRestoreFailed = onRestoreFailed,
            onWaiting = { karingCancellation.register(attempt) },
            onStarting = { karingCancellation.release(attempt) },
            onHandoverReleased = onHandoverReleased,
            validateBeforeHandover = validateBeforeHandover,
            prepareBeforeHandover = prepareBeforeHandover,
            expectedRoute = expectedRoute,
            retryCancelledWithoutStart = retryCancelledWithoutStart,
            onRestoreResult = onRestoreResult,
            start = start,
        )
    } finally {
        karingCancellation.release(attempt)
    }
}

internal suspend fun finishKaringHandover(
    success: Boolean,
    cleanupComplete: Boolean = false,
    handover: KaringHandover = defaultKaringHandover,
): KaringRestoreResult {
    return handover.finish(success, cleanupComplete)
}
