package ru.ozero.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Path
import org.json.JSONObject
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.engines.byedpi.replaceStrategyFile
import ru.ozero.desktop.settings.DesktopPrivateFiles

internal class DesktopStrategyOptions(
    file: Path?,
    initial: StrategyTestSettings = StrategyTestSettings(
        evolutionPopulationSize = 25, evolutionMaxGenerations = 10, evolutionEliteCount = 5,
    ),
) {
    private val path = file?.toAbsolutePath()?.normalize()
    private val loaded = runCatching { path?.let(::readOptions) ?: initial.normalized() }
    var value by mutableStateOf(loaded.getOrDefault(initial))
        private set
    var failed by mutableStateOf(loaded.isFailure)
        private set

    fun update(settings: StrategyTestSettings) {
        if (loaded.isFailure) return
        val normalized = settings.normalized().copy(customStrategies = settings.customStrategies.take(16_384))
        failed = runCatching {
            path?.let { writeOptions(it, normalized) }
            value = normalized
        }.isFailure
    }
}

private const val OPTIONS_LIMIT = 128 * 1024

private fun readOptions(path: Path): StrategyTestSettings? {
    val bytes = DesktopPrivateFiles.snapshot(path, OPTIONS_LIMIT, "ByeDPI") ?: return null
    try {
        val json = JSONObject(bytes.decodeToString())
        require(json.getInt("version") == 1)
        return StrategyTestSettings(
            requestsPerDomain = json.getInt("requestsPerDomain"),
            concurrentLimit = json.getInt("concurrentLimit"),
            timeoutSeconds = json.getInt("timeoutSeconds"),
            delayBetweenMs = json.getLong("delayBetweenMs"),
            useCustomStrategies = json.getBoolean("useCustomStrategies"),
            customStrategies = json.getString("customStrategies").take(16_384),
            evolutionMode = json.getBoolean("evolutionMode"),
            evolutionPopulationSize = json.getInt("evolutionPopulationSize"),
            evolutionMaxGenerations = json.getInt("evolutionMaxGenerations"),
            evolutionMutationRate = json.getDouble("evolutionMutationRate").toFloat(),
            evolutionEliteCount = json.getInt("evolutionEliteCount"),
            evolutionTargetFitness = json.getDouble("evolutionTargetFitness").toFloat(),
        ).normalized()
    } finally {
        bytes.fill(0)
    }
}

private fun writeOptions(path: Path, settings: StrategyTestSettings) {
    val bytes = with(settings) {
        JSONObject().put("version", 1)
            .put("requestsPerDomain", requestsPerDomain)
            .put("concurrentLimit", concurrentLimit)
            .put("timeoutSeconds", timeoutSeconds)
            .put("delayBetweenMs", delayBetweenMs)
            .put("useCustomStrategies", useCustomStrategies)
            .put("customStrategies", customStrategies)
            .put("evolutionMode", evolutionMode)
            .put("evolutionPopulationSize", evolutionPopulationSize)
            .put("evolutionMaxGenerations", evolutionMaxGenerations)
            .put("evolutionMutationRate", evolutionMutationRate)
            .put("evolutionEliteCount", evolutionEliteCount)
            .put("evolutionTargetFitness", evolutionTargetFitness)
            .toString().toByteArray()
    }
    try {
        require(bytes.size <= OPTIONS_LIMIT)
        replaceStrategyFile(path, bytes)
    } finally {
        bytes.fill(0)
    }
}
