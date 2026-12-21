package ru.ozero.desktop.vpn.core

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinReg
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ru.ozero.desktop.DesktopVpnRoutes
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

internal fun isKaringOwner(owner: String?): Boolean =
    owner?.lowercase()?.removeSuffix(".exe") in setOf("karing", "karingservice", "karingservices")

internal object KaringScheme {
    private const val DISCONNECT = "karing://disconnect?background=true"
    private const val CONNECT = "karing://connect?background=true"

    fun send(connect: Boolean): Boolean = runCatching {
        val uri = if (connect) CONNECT else DISCONNECT
        when {
            System.getProperty("os.name").startsWith("Linux", true) -> linux(uri)
            System.getProperty("os.name").startsWith("Windows", true) -> windows(uri)
            else -> false
        }
    }.getOrDefault(false)

    private fun linux(uri: String): Boolean {
        val handler = BoundedProcessOutput.run(
            { ProcessBuilder("xdg-mime", "query", "default", "x-scheme-handler/karing").redirectErrorStream(true).start() },
            3_000,
            1_024,
        ).trim()
        if (handler != "karing.desktop") return false
        val home = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
            ?: Path.of(System.getProperty("user.home"), ".local", "share").toString()
        val dirs = System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share"
        val desktop = (listOf(home) + dirs.split(':')).asSequence()
            .filter { Path.of(it).isAbsolute }
            .map { Path.of(it, "applications", handler) }
            .firstOrNull { Files.isRegularFile(it) } ?: return false
        val entry = Files.readString(desktop)
        val exec = entry.lineSequence().firstOrNull { it.startsWith("Exec=") }?.removePrefix("Exec=") ?: return false
        if (!Regex("""(?:^|/|")karing(?:[" ]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(exec)) return false
        val process = ProcessBuilder("gio", "launch", desktop.toString(), uri)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroy()
            return false
        }
        return process.exitValue() == 0
    }

    private fun windows(uri: String): Boolean {
        val choiceKey = """Software\Microsoft\Windows\Shell\Associations\UrlAssociations\karing\UserChoice"""
        val progId = if (Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, choiceKey)) {
            Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, choiceKey, "ProgId")
        } else {
            "karing"
        }
        if (!Regex("[A-Za-z0-9._-]+").matches(progId)) return false
        val command = Advapi32Util.registryGetStringValue(
            WinReg.HKEY_CLASSES_ROOT,
            """$progId\shell\open\command""",
            "",
        )
        val executable = Regex("""^\s*(?:"([^"]+)"|([^\s]+))""").find(command)
            ?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: return false
        val path = Path.of(executable)
        if (!path.isAbsolute || !path.fileName.toString().equals("karing.exe", true) || !Files.isRegularFile(path)) return false
        val result = Shell32.INSTANCE.ShellExecute(null, "open", uri, null, null, 4)
        return result.toLong() > 32
    }
}

private val karingHandoverPending = AtomicBoolean(false)

private suspend fun karingWindowsConflict(): DesktopEngineStartOutcome.Failed? {
    if (!System.getProperty("os.name").startsWith("Windows", true)) return null
    val routes = withContext(Dispatchers.IO) { DesktopVpnRoutes.snapshot() } ?: return null
    val owner = routes.singleOrNull() ?: return null
    if (!Regex("""\bkaring\b""", RegexOption.IGNORE_CASE).containsMatchIn(owner.displayName)) return null
    return DesktopEngineStartOutcome.Failed(
        cleanupComplete = true,
        message = "Обнаружен активный VPN Karing.",
        errorCode = "ROUTE_CONFLICT",
        conflictInterface = owner.interfaceName,
        conflictOwner = "karing",
    )
}

internal suspend fun startWithKaringHandover(
    consent: Boolean,
    systemVpn: Boolean = false,
    start: suspend () -> DesktopEngineStartOutcome,
): DesktopEngineStartOutcome {
    val initial = (if (consent && systemVpn) karingWindowsConflict() else null) ?: start()
    val failure = initial as? DesktopEngineStartOutcome.Failed ?: return initial
    if (!consent || !systemVpn || !failure.cleanupComplete || failure.errorCode != "ROUTE_CONFLICT" ||
        !isKaringOwner(failure.conflictOwner) || failure.conflictInterface == null
    ) return initial
    val original = withContext(Dispatchers.IO) { DesktopVpnRoutes.snapshot() } ?: return initial
    if (original.size != 1 || original.none { it.interfaceName.equals(failure.conflictInterface, true) }) return initial
    if (!karingHandoverPending.compareAndSet(false, true)) return initial
    var dispatched = false
    var retryStarted = false
    try {
        withContext(NonCancellable + Dispatchers.IO) { dispatched = KaringScheme.send(false) }
        if (!dispatched) return failure.copy(message = "Не удалось отправить команду отключения Karing.")
        var emptyObservations = 0
        repeat(15) {
            val routes = withContext(Dispatchers.IO) { DesktopVpnRoutes.snapshot() }
            emptyObservations = if (routes != null && routes.isEmpty()) emptyObservations + 1 else 0
            if (emptyObservations >= 2) {
                val result = start()
                retryStarted = result == DesktopEngineStartOutcome.Started
                return result
            }
            delay(1_000)
        }
        return failure.copy(message = "Не удалось подтвердить отключение VPN Karing.")
    } finally {
        if (!retryStarted) {
            if (dispatched) finishKaringHandover(false) else karingHandoverPending.set(false)
        }
    }
}

internal suspend fun finishKaringHandover(success: Boolean) {
    if (!karingHandoverPending.compareAndSet(true, false) || success) return
    withContext(NonCancellable + Dispatchers.IO) {
        repeat(15) {
            val routes = DesktopVpnRoutes.snapshot()
            if (routes != null && routes.isEmpty()) {
                KaringScheme.send(true)
                return@withContext
            }
            delay(1_000)
        }
    }
}
