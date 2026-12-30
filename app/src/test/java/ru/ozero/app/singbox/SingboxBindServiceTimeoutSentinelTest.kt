package ru.ozero.app.singbox

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SingboxBindServiceTimeoutSentinelTest {

    @Test
    fun `should SingboxEngine call unbindService on bind timeout`() {
        val root = locateRepoRoot()
        val binding = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceBinding.kt",
        )
        assertTrue(binding.isFile, "SingboxServiceBinding.kt must exist")
        val content = binding.readText()

        val bindOrFail = content.singboxBlock("fun bindOrFail(")
        val timeout = bindOrFail.singboxBlock("if (!connected)")

        assertTrue(
            timeout.contains("unbindService(conn,") && timeout.contains("StartResult.Failure"),
            "bindOrFail must call unbindService on timeout — otherwise next start() " +
                "gets IllegalStateException from double-bind",
        )
        assertTrue(
            bindOrFail.contains("await(") || bindOrFail.contains("CountDownLatch"),
            "bindOrFail must use CountDownLatch or await for bind timeout detection",
        )
        assertTrue(
            bindOrFail.contains("StartResult.Failure"),
            "bindOrFail must return StartResult.Failure on timeout — not throw, not hang",
        )
        assertTrue(
            content.contains("CONNECT_TIMEOUT_S = 15L"),
            "isolated engine bind must allow a cold process to initialize before failing",
        )
    }

    @Test
    fun `should SingboxEngine use explicit ComponentName not implicit intent`() {
        val root = locateRepoRoot()
        val content = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceBinding.kt",
        ).readText()

        assertTrue(
            content.contains("ComponentName"),
            "SingboxEngine must use explicit ComponentName for bindService — " +
                "implicit intents to services fail on Android 5+ (SecurityException)",
        )
        assertTrue(
            content.contains("SingboxEngineService"),
            "ComponentName must reference SingboxEngineService class",
        )
    }

    @Test
    fun `should SingboxEngine handle DeathRecipient for binder death`() {
        val root = locateRepoRoot()
        val content = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceConnection.kt",
        ).readText()

        assertTrue(
            content.contains("DeathRecipient") || content.contains("linkToDeath"),
            "SingboxEngine must handle binder death via DeathRecipient — " +
                ":engine_singbox crash must not leave dangling binder reference in main process",
        )
    }

    @Test
    fun `should SingboxEngine handle onBindingDied callback`() {
        val root = locateRepoRoot()
        val content = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceConnection.kt",
        ).readText()

        assertTrue(
            content.contains("onBindingDied"),
            "SingboxEngine must implement onBindingDied — OS calls this when service process dies, " +
                "without it the ServiceConnection leaks and next bind() hangs",
        )
    }

    @Test
    fun `should singbox-core build gradle use implementation not compileOnly for go-stubs`() {
        val root = locateRepoRoot()
        val gradle = File(root, "singbox-core/build.gradle.kts")
        assertTrue(gradle.isFile, "singbox-core/build.gradle.kts must exist")
        val content = gradle.readText()
        val stubsDecl = content.lines().firstOrNull { it.contains("libs-stubs") }
        assertTrue(
            stubsDecl != null && stubsDecl.trimStart().startsWith("implementation("),
            "singbox-core/build.gradle.kts must use implementation(libs-stubs) not compileOnly — " +
                "compileOnly omits go.Seq classes from DEX; libbox.so calls GetMethodID on URnetwork's " +
                "incompatible go.Seq → JniAbort SIGSEGV. Actual decl: $stubsDecl",
        )
    }

    @Test
    fun `should strip URnetwork Go runtime before packaging SDK`() {
        val root = locateRepoRoot()
        val gradle = File(root, "app/build.gradle.kts")
        val task = File(root, "buildSrc/src/main/kotlin/binaries/StripGoClassesFromAarTask.kt")
        assertTrue(gradle.readText().contains("stripUrnetworkGoRuntime"))
        assertTrue(task.readText().contains("entry.name.startsWith(\"go/\")"))
        assertTrue(
            gradle.readText().contains(
                "implementation(files(strippedUrnetworkSdk).builtBy(stripUrnetworkGoRuntime))",
            ),
        )
    }

    @Test
    fun `should SingboxEngine call onProcessDied from DeathRecipient and service callbacks`() {
        val root = locateRepoRoot()
        val engine = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()
        val binding = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceBinding.kt",
        ).readText()
        val connection = File(
            root,
            "engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxServiceConnection.kt",
        ).readText()

        assertTrue(
            engine.contains("private val onProcessDied: () -> Unit") &&
                engine.contains(
                    "SingboxServiceBinding(\n" +
                        "        context, engineScope, state, ::releaseDisconnectedSession, onProcessDied,\n    )",
                ) &&
                engine.contains("binding.bindOrFail()") &&
                binding.contains("private val processDied: () -> Unit") &&
                binding.contains(": SingboxServiceConnection.Host") &&
                binding.contains("override fun onProcessDied() = processDied()") &&
                binding.singboxBlock("fun bindOrFail(").contains("SingboxServiceConnection(connectionId, latch, this)"),
            "SingboxEngine must have onProcessDied callback parameter — " +
                "missing callback means binder death never clears tunnel state (stuck Amber button)",
        )
        val connected = connection.singboxBlock("override fun onServiceConnected(")
        val deathBlock = connected.singboxBlock("val recipient = IBinder.DeathRecipient")
        assertTrue(
            connected.contains("binder.linkToDeath(recipient, 0)") && deathBlock.contains("onProcessDied()"),
            "DeathRecipient lambda must call onProcessDied() — " +
                "otherwise :engine_singbox crash leaves TunnelController in Connecting/Switching state forever",
        )
        assertTrue(
            connection.singboxBlock("override fun onServiceDisconnected(").contains("handleDisconnect("),
            "onServiceDisconnected must delegate to handleDisconnect — " +
                "system unbind must also clear tunnel state",
        )
        assertTrue(
            connection.singboxBlock("override fun onBindingDied(").contains("handleDisconnect("),
            "onBindingDied must delegate to handleDisconnect — " +
                "binding death must also clear tunnel state",
        )
        assertTrue(
            connection.singboxBlock("private fun handleDisconnect(").contains("onProcessDied()"),
            "Both service callbacks must notify the controller through handleDisconnect",
        )
    }

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("repo root not found")
    }
}

private val nonCode = Regex("""//[^\n]*|/\*[\s\S]*?\*/|"{3}[\s\S]*?"{3}|"(?:\\.|[^"\\])*+"|'(?:\\.|[^'\\])'""")

internal fun String.singboxBlock(marker: String): String {
    val code = replace(nonCode, " ")
    val start = Regex("""${Regex.escape(marker)}[^\n{]*\{""").find(code)
        ?: error("Missing block for $marker")
    val open = start.range.last
    var depth = 1
    for (index in open + 1 until code.length) {
        when (code[index]) {
            '{' -> depth++
            '}' -> depth--
        }
        if (depth == 0) return code.substring(open + 1, index)
    }
    error("Unclosed block for $marker")
}
