package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.singboxconfig.clearPsiphonProxyEnvironment
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.PsiphonSession
import ru.ozero.singboxconfig.PsiphonWorkspace
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

internal class DesktopPsiphonSession(
    resource: (String) -> InputStream? = { DesktopPsiphonSession::class.java.classLoader.getResourceAsStream(it) },
    processBuilder: (List<String>) -> ProcessBuilder = { ProcessBuilder(it) },
    launch: (ProcessBuilder) -> Process = ::startParentBoundProcess,
    verify: suspend (Int) -> Boolean = { SingboxHttp204RoutedProbe().probeLatencyMs(it) >= 0 },
) : LocalProxySession by PsiphonSession(
    stage = { stagePsiphon(resource) },
    verify = verify,
    launch = {
        val builder = processBuilder(parentBoundCommand(listOf(it.executable.absolutePath)))
            .directory(it.directory).redirectError(ProcessBuilder.Redirect.DISCARD)
        clearPsiphonProxyEnvironment(builder.environment())
        launch(builder)
    },
)

private fun stagePsiphon(resource: (String) -> InputStream?): PsiphonWorkspace {
    val os = System.getProperty("os.name").lowercase(Locale.ROOT)
    val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)
    require(arch == "amd64" || arch == "x86_64") { "Psiphon is unsupported on this platform" }
    val windows = os.startsWith("windows")
    require(windows || os.startsWith("linux")) { "Psiphon is unsupported on this platform" }
    val target = if (windows) "windows-x86_64" else "linux-x86_64"
    val name = if (windows) "ozero-psiphon.exe" else "ozero-psiphon"
    val folder = DesktopExecutableWorkspace.create("ozero-psiphon-").toFile()
    try {
        val executable = File(folder, name)
        val source = checkNotNull(
            resource("native/psiphon/$target/$name"),
        ) { "Psiphon runtime is unavailable" }
        source.use { input ->
            executable.outputStream().use { output ->
                copyPsiphonExecutable(input, output)
            }
        }
        check(windows || executable.setExecutable(true, true)) { "Psiphon runtime is unavailable" }
        return PsiphonWorkspace(folder, executable)
    } catch (failure: Throwable) {
        folder.deleteRecursively()
        throw failure
    }
}

internal fun copyPsiphonExecutable(input: InputStream, output: OutputStream, limit: Long = 128L * 1024 * 1024) {
    val buffer = ByteArray(8192)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        check(total <= limit) { "Psiphon runtime is invalid" }
        output.write(buffer, 0, count)
    }
    check(total > 0) { "Psiphon runtime is invalid" }
}
