package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Test-only ordinary child process. Never logs paths, output, credentials or environment contents. */
internal object WindowsChildLaunchDiagnostic {
    enum class Stage(val label: String) {
        PROFILE_READABLE("profile-readable"),
        CWD_READABLE("cwd-readable"),
        JAVA_AVAILABLE("java-available"),
        FALLBACK_SELECTED("fallback-selected"),
        CHILD_AVAILABLE("child-available"),
        ATTEMPTED("attempted"),
        STARTED("started"),
        STDIN_CLOSED("stdin-closed"),
        OUTPUT_PRESENT("output-present"),
        EXITED("exited"),
        EXIT_OK("exit-ok"),
        CLEANUP_VERIFIED("cleanup-verified"),
    }

    enum class ChildKind { JAVA_VERSION, WINDOWS_ECHO }

    fun currentMarkers(): List<String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java.exe")
        val javaAvailable = Files.isRegularFile(java) && Files.isReadable(java)
        // The packaged jlink runtime may omit native command launchers. The fixed fallback
        // is a normal Windows command printing only a constant, never user-supplied input.
        val kind = if (javaAvailable) ChildKind.JAVA_VERSION else ChildKind.WINDOWS_ECHO
        val executable = if (javaAvailable) java else Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe")
        return markers(
            probe(executable, Path.of(System.getProperty("user.dir")), Path.of(System.getProperty("user.home")), kind),
        )
    }

    internal fun probe(
        executable: Path,
        workingDirectory: Path,
        profile: Path,
        kind: ChildKind = ChildKind.JAVA_VERSION,
    ): Map<Stage, Boolean> {
        val states = Stage.entries.associateWith { false }.toMutableMap()
        states[Stage.PROFILE_READABLE] = Files.isDirectory(profile) && Files.isReadable(profile)
        states[Stage.CWD_READABLE] = Files.isDirectory(workingDirectory) && Files.isReadable(workingDirectory)
        states[Stage.CHILD_AVAILABLE] = Files.isRegularFile(executable) && Files.isReadable(executable)
        states[Stage.JAVA_AVAILABLE] = kind == ChildKind.JAVA_VERSION && states[Stage.CHILD_AVAILABLE] == true
        states[Stage.FALLBACK_SELECTED] = kind == ChildKind.WINDOWS_ECHO
        if (states[Stage.CWD_READABLE] != true || states[Stage.CHILD_AVAILABLE] != true) return states
        val arguments = when (kind) {
            ChildKind.JAVA_VERSION -> listOf("-version")
            ChildKind.WINDOWS_ECHO -> listOf("/d", "/c", "echo OZERO_BENIGN_CHILD")
        }
        states[Stage.ATTEMPTED] = true
        val child = try {
            ProcessBuilder(listOf(executable.toString()) + arguments)
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true)
                .start()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return states
        states[Stage.STARTED] = true
        try {
            states[Stage.STDIN_CLOSED] = runCatching { child.outputStream.close() }.isSuccess
            states[Stage.EXITED] = child.waitFor(5, TimeUnit.SECONDS)
            if (states[Stage.EXITED] == true) {
                states[Stage.EXIT_OK] = child.exitValue() == 0
                // Both harmless children print a small result. Never block on reads or keep its bytes.
                states[Stage.OUTPUT_PRESENT] = runCatching { child.inputStream.available() > 0 }.getOrDefault(false)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (child.isAlive) {
                runCatching { child.destroyForcibly() }
                try {
                    child.waitFor(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            states[Stage.CLEANUP_VERIFIED] = !child.isAlive
            runCatching { child.inputStream.close() }
            runCatching { child.errorStream.close() }
            runCatching { child.outputStream.close() }
        }
        return states
    }

    internal fun markers(states: Map<Stage, Boolean>): List<String> = Stage.entries.map { stage ->
        "package:direct-child-probe-${stage.label}-${states[stage] == true}"
    }
}
