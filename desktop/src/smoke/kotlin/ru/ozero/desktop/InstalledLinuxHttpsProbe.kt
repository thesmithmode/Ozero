package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Used only after the installed smoke has verified its root-owned private namespace receipt. */
internal fun awaitInstalledHttpsProbe(
    flag: String,
    directoryName: String,
    label: String,
    environment: (String) -> String? = System::getenv,
    root: Path = Path.of("/run/ozero-policy-lab"),
) {
    if (environment(flag) != "1") return
    val directory = root.resolve(directoryName)
    check(Files.isDirectory(directory))
    Files.writeString(directory.resolve("ready"), "ready")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75)
    val result = directory.resolve("result")
    while (!Files.exists(result)) {
        check(System.nanoTime() < deadline) { "$label HTTPS lab timed out" }
        Thread.sleep(100)
    }
    check(Files.readString(result) == "ok") { "$label HTTPS lab failed" }
    InstalledHandoverHttpsEvidence.record(flag)
}
