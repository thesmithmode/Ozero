package ru.ozero.desktop

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection

/** Installed-package smoke for runtime dispatch, failed-start completion, and diagnostic redaction. */
internal object DesktopLinuxPackageSmoke {
    fun run() {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux package smoke is available only on Linux"
        }
        runBlocking {
            withContext(Dispatchers.Main) { Unit }
            val directory = Files.createTempDirectory("ozero-package-smoke-")
            val failure = IllegalStateException("token=package-smoke-secret")
            val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore(directory.resolve("routing.json")))
            try {
                val outcome = runtime.startTargets(
                    targets = emptyList(),
                    bypassLan = false,
                    targetFactories = listOf(PolicyTunTargetFactory("package-smoke") { throw failure }),
                    activeEngineId = "package-smoke",
                ).get(5, TimeUnit.SECONDS)
                check(outcome is DesktopProxyConnection.StartOutcome.Failed)
                val startupFailure = requireNotNull(outcome.failure)
                check(startupFailure === failure)
                withContext(Dispatchers.Main) {
                    val snapshot = runtime.snapshot()
                    check(snapshot.state == ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED) {
                        "Failed startup did not return to STOPPED"
                    }
                    check(!snapshot.operationPending) {
                        "Connect remained pending after a failed startup"
                    }
                    check(!snapshot.errorMessage.isNullOrBlank()) {
                        "Failed startup did not retain an error for the UI"
                    }
                    check(!snapshot.errorMessage.orEmpty().contains("package-smoke-secret")) {
                        "Failed startup exposed a secret in the UI error"
                    }
                }

                val store = DesktopLogStore(directory.resolve("desktop.log"))
                DesktopConnectionDiagnostics.recordFailure(
                    store,
                    "Package smoke",
                    outcome.message,
                    startupFailure,
                )
                val entries = store.readRecent()
                check(entries.any { it.contains("failure: java.lang.IllegalStateException") })
                check(entries.any { it.contains("at ru.ozero.desktop.DesktopLinuxPackageSmoke") })
                check(entries.none { it.contains("package-smoke-secret") })
            } finally {
                runtime.close()
                directory.toFile().deleteRecursively()
            }
        }
        println("OZERO_LINUX_PACKAGE_SMOKE_OK")
    }
}
