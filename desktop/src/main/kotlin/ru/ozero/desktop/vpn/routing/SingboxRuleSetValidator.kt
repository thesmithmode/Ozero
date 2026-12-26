package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime

/** Uses the same decoder as the installed policy engine, without starting a tunnel. */
internal class SingboxRuleSetValidator : RuleSetValidator {
    private var runtime: BundledSingboxRuntime? = null

    override fun validate(path: Path) = validateWithTimeout(path, MAX_VALIDATION_MILLIS)

    override fun validateWithTimeout(path: Path, timeoutMillis: Long) {
        require(timeoutMillis in 1..MAX_VALIDATION_MILLIS) { "Rule-set validation timeout is invalid" }
        val engine = runtime ?: try {
            BundledSingboxRuntime.extract().also { runtime = it }
        } catch (failure: RuntimeException) {
            throw IOException("не удалось загрузить проверку списка правил", failure)
        }
        val config = Files.createTempFile(engine.runtimeDirectory, "ruleset-check-", ".json")
        try {
            val ruleSet = JSONObject()
                .put("type", "local")
                .put("tag", "validation")
                .put("format", "binary")
                .put("path", path.toAbsolutePath().toString())
            val routeRule = JSONObject()
                .put("rule_set", JSONArray().put("validation"))
                .put("action", "route")
                .put("outbound", "direct")
            val document = JSONObject()
                .put("log", JSONObject().put("disabled", true))
                .put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")))
                .put(
                    "route",
                    JSONObject()
                        .put("rule_set", JSONArray().put(ruleSet))
                        .put("rules", JSONArray().put(routeRule))
                        .put("final", "direct"),
                )
            Files.writeString(config, document.toString())
            val process = ProcessBuilder(engine.executable.toString(), "check", "-c", config.toString())
                .directory(engine.runtimeDirectory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                        environment()["LD_LIBRARY_PATH"] = engine.runtimeDirectory.toString()
                    }
                }
                .start()
            checkProcess(process, timeoutMillis)
        } finally {
            Files.deleteIfExists(config)
        }
    }

    private fun checkProcess(process: Process, timeoutMillis: Long) {
        try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                throw IOException("проверка списка правил превысила время ожидания")
            }
            if (process.exitValue() != 0) throw IOException("sing-box отклонил список правил")
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("проверка списка правил прервана", failure)
        } finally {
            stopProcess(process)
        }
    }

    private fun stopProcess(process: Process) {
        if (!process.isAlive) return
        process.destroyForcibly()
        try {
            process.waitFor(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        runtime?.close()
        runtime = null
    }

    private companion object {
        const val MAX_VALIDATION_MILLIS = 30_000L
    }
}
