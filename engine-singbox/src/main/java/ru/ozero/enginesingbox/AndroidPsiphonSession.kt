package ru.ozero.enginesingbox

import android.content.Context
import android.os.Build
import ru.ozero.singboxconfig.clearPsiphonProxyEnvironment
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.PsiphonSession
import ru.ozero.singboxconfig.PsiphonWorkspace
import java.io.File

internal class AndroidPsiphonSession(
    context: Context,
    launch: (ProcessBuilder) -> Process = { it.start() },
    verify: suspend (Int) -> Boolean = { SingboxHttp204RoutedProbe().probeLatencyMs(it) >= 0 },
) : LocalProxySession by PsiphonSession(
    stage = {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libozero_psiphon.so")
        check(executable.isFile && executable.canExecute()) { "Psiphon is unavailable on this device" }
        val folder = File.createTempFile("psiphon-", "", context.cacheDir)
        check(folder.delete() && folder.mkdir()) { "Psiphon workspace unavailable" }
        PsiphonWorkspace(folder, executable)
    },
    verify = verify,
    forceStop = { forceStopPsiphon(it, Build.VERSION.SDK_INT) },
    launch = {
        val builder = ProcessBuilder(it.executable.absolutePath).directory(it.directory)
            .redirectError(File("/dev/null")).apply {
                clearPsiphonProxyEnvironment(environment())
            }
        launch(builder)
    },
)

internal fun forceStopPsiphon(process: Process, api: Int) {
    if (api >= 26) process.destroyForcibly() else process.destroy()
}
