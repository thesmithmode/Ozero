package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletionStage

/** Selects a service-protected image before starting; a running child is never replaced. */
internal class WindowsSelectablePolicyProcess(initialExecutable: Path) : PolicyTunProcess {
    private val defaultExecutable = initialExecutable

    @Volatile private var delegate: PolicyTunProcess = create(initialExecutable)

    @Synchronized
    fun select(executable: Path) {
        check(delegate.state() is PolicyTunProcess.State.Stopped) { "Classifier process is still active" }
        delegate = create(executable)
    }

    @Synchronized
    fun reset() = select(defaultExecutable)

    @Synchronized
    override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
        delegate.start(configJson, privateDataDirectory)

    @Synchronized
    override fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: () -> Boolean,
        readinessTimeoutMillis: Long,
    ): PolicyTunProcess.State = delegate.start(configJson, privateDataDirectory, readinessProbe, readinessTimeoutMillis)

    override fun state(): PolicyTunProcess.State = delegate.state()
    override fun exitSignal(): CompletionStage<Int>? = delegate.exitSignal()
    override fun stop(): PolicyTunProcess.State = delegate.stop()

    private fun create(path: Path): PolicyTunProcess = BundledPolicyTunProcess(DesktopSingboxProcess(path))
}
