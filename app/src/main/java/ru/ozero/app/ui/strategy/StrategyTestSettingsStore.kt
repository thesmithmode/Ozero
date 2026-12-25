package ru.ozero.app.ui.strategy

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException

interface StrategyTestSettingsStore {
    fun load(): StrategyTestSettings
    fun loadForBackup(): StrategyTestSettings = throw IOException("Local strategy settings backup read is unavailable")
    fun save(settings: StrategyTestSettings)
    fun prepareBackupWrite(transform: (StrategyTestSettings) -> StrategyTestSettings): PreparedStrategyBackupWrite =
        throw IOException("Local strategy settings backup snapshot is unavailable")
}

class SharedPrefsStrategyTestSettingsStore internal constructor(
    private val prefs: SharedPreferences,
) : StrategyTestSettingsStore {

    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    private var generation = 0L

    @Synchronized
    override fun load(): StrategyTestSettings = StrategyTestSettings(
        requestsPerDomain = prefs.getInt(KEY_REQUESTS_PER_DOMAIN, 1),
        concurrentLimit = prefs.getInt(KEY_CONCURRENT_LIMIT, 20),
        timeoutSeconds = prefs.getInt(KEY_TIMEOUT_SECONDS, 5),
        delayBetweenMs = prefs.getLong(KEY_DELAY_BETWEEN_MS, 500L),
        useCustomStrategies = prefs.getBoolean(KEY_USE_CUSTOM, false),
        customStrategies = (prefs.getString(KEY_CUSTOM_STRATEGIES, "") ?: "").take(MAX_CUSTOM_STRATEGIES_LEN),
        evolutionMode = prefs.getBoolean(KEY_EVOLUTION_MODE, true),
        evolutionPopulationSize = prefs.getInt(KEY_EVOLUTION_POPULATION_SIZE, 25),
        evolutionMaxGenerations = prefs.getInt(KEY_EVOLUTION_MAX_GENERATIONS, 10),
        evolutionMutationRate = prefs.getFloat(KEY_EVOLUTION_MUTATION_RATE, 0.2f),
        evolutionEliteCount = prefs.getInt(KEY_EVOLUTION_ELITE_COUNT, 5),
        evolutionTargetFitness = prefs.getFloat(KEY_EVOLUTION_TARGET_FITNESS, 0.85f),
    ).normalized()

    @Synchronized
    override fun loadForBackup(): StrategyTestSettings {
        // Unlike a restore, export must not repair or replace readable wrong-type values.
        val before = snapshot()
        val defaultValues = values(StrategyTestSettings())
        if (before.any { (key, value) -> value.javaClass != defaultValues.getValue(key).javaClass }) {
            throw IOException("Cannot decode local strategy settings for backup")
        }
        return load()
    }

    @Synchronized
    override fun save(settings: StrategyTestSettings) {
        generation++
        editOwned(values(settings)).apply()
    }

    @Synchronized
    override fun prepareBackupWrite(
        transform: (StrategyTestSettings) -> StrategyTestSettings,
    ): PreparedStrategyBackupWrite {
        val before = snapshot()
        val replacement = values(transform(loadForBackup(before)))
        val originalGeneration = generation
        var attemptedGeneration: Long? = null
        return PreparedStrategyBackupWrite(
            write = {
                synchronized(this) {
                    if (generation != originalGeneration || snapshot() != before) {
                        throw IOException("Local strategy settings changed during backup restore")
                    }
                    // commit(false) may already have changed the in-memory preferences.
                    attemptedGeneration = ++generation
                    commitExact(replacement)
                }
            },
            rollback = {
                synchronized(this) {
                    attemptedGeneration?.let { attempted ->
                        val current = snapshot()
                        if (generation != attempted || (current != before && current != replacement)) {
                            throw IOException("Local strategy settings changed during backup restore")
                        }
                        generation++
                        commitExact(before)
                        attemptedGeneration = null
                    }
                }
            },
        )
    }

    private fun snapshot(): Map<String, Any> {
        val raw = try {
            prefs.all
        } catch (_: RuntimeException) {
            throw IOException("Cannot read local strategy settings snapshot")
        }
        return raw.filterKeys { it in OWNED_KEYS }.mapValues { (_, value) ->
            when (value) {
                is Int, is Long, is Boolean, is Float, is String -> value
                is Set<*> -> copyStringSet(value)
                else -> throw IOException("Unsupported local strategy settings value")
            }
        }
    }

    private fun loadForBackup(before: Map<String, Any>): StrategyTestSettings = try {
        load()
    } catch (_: ClassCastException) {
        // Repair readable wrong-type preferences as before, but only when the raw
        // state is known exactly and can be restored. An unreadable store must fail.
        val defaults = StrategyTestSettings()
        val defaultValues = values(defaults)
        if (before.none { (key, value) -> value.javaClass != defaultValues.getValue(key).javaClass }) {
            throw IOException("Cannot decode local strategy settings snapshot")
        }
        defaults
    }

    private fun copyStringSet(values: Set<*>): Set<String> = values.map { value ->
        if (value !is String) throw IOException("Unsupported local strategy settings value")
        value
    }.toSet()

    private fun commitExact(values: Map<String, Any>) {
        if (!editOwned(values).commit() || snapshot() != values) {
            throw IOException("Cannot persist local strategy settings backup data")
        }
    }

    private fun editOwned(values: Map<String, Any>): SharedPreferences.Editor {
        val editor = prefs.edit()
        for (key in OWNED_KEYS) {
            when (val value = values[key]) {
                null -> editor.remove(key)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, copyStringSet(value))
                else -> throw IOException("Unsupported local strategy settings value")
            }
        }
        return editor
    }

    private fun values(settings: StrategyTestSettings): Map<String, Any> {
        val normalized = settings.normalized()
        return mapOf(
            KEY_REQUESTS_PER_DOMAIN to normalized.requestsPerDomain,
            KEY_CONCURRENT_LIMIT to normalized.concurrentLimit,
            KEY_TIMEOUT_SECONDS to normalized.timeoutSeconds,
            KEY_DELAY_BETWEEN_MS to normalized.delayBetweenMs,
            KEY_USE_CUSTOM to normalized.useCustomStrategies,
            KEY_CUSTOM_STRATEGIES to normalized.customStrategies.take(MAX_CUSTOM_STRATEGIES_LEN),
            KEY_EVOLUTION_MODE to normalized.evolutionMode,
            KEY_EVOLUTION_POPULATION_SIZE to normalized.evolutionPopulationSize,
            KEY_EVOLUTION_MAX_GENERATIONS to normalized.evolutionMaxGenerations,
            KEY_EVOLUTION_MUTATION_RATE to normalized.evolutionMutationRate,
            KEY_EVOLUTION_ELITE_COUNT to normalized.evolutionEliteCount,
            KEY_EVOLUTION_TARGET_FITNESS to normalized.evolutionTargetFitness,
        )
    }

    companion object {
        private const val PREFS_NAME = "byedpi_proxytest"
        private const val KEY_REQUESTS_PER_DOMAIN = "byedpi_proxytest_requests_per_domain"
        private const val KEY_CONCURRENT_LIMIT = "byedpi_proxytest_concurrent_limit"
        private const val KEY_TIMEOUT_SECONDS = "byedpi_proxytest_timeout_seconds"
        private const val KEY_DELAY_BETWEEN_MS = "byedpi_proxytest_delay_between_ms"
        private const val KEY_USE_CUSTOM = "byedpi_proxytest_use_custom"
        private const val KEY_CUSTOM_STRATEGIES = "byedpi_proxytest_custom_strategies"
        private const val KEY_EVOLUTION_MODE = "byedpi_proxytest_evolution_mode"
        private const val KEY_EVOLUTION_POPULATION_SIZE = "byedpi_proxytest_evolution_population_size"
        private const val KEY_EVOLUTION_MAX_GENERATIONS = "byedpi_proxytest_evolution_max_generations"
        private const val KEY_EVOLUTION_MUTATION_RATE = "byedpi_proxytest_evolution_mutation_rate"
        private const val KEY_EVOLUTION_ELITE_COUNT = "byedpi_proxytest_evolution_elite_count"
        private const val KEY_EVOLUTION_TARGET_FITNESS = "byedpi_proxytest_evolution_target_fitness"
        private const val MAX_CUSTOM_STRATEGIES_LEN = 16_384
        private val OWNED_KEYS = setOf(
            KEY_REQUESTS_PER_DOMAIN,
            KEY_CONCURRENT_LIMIT,
            KEY_TIMEOUT_SECONDS,
            KEY_DELAY_BETWEEN_MS,
            KEY_USE_CUSTOM,
            KEY_CUSTOM_STRATEGIES,
            KEY_EVOLUTION_MODE,
            KEY_EVOLUTION_POPULATION_SIZE,
            KEY_EVOLUTION_MAX_GENERATIONS,
            KEY_EVOLUTION_MUTATION_RATE,
            KEY_EVOLUTION_ELITE_COUNT,
            KEY_EVOLUTION_TARGET_FITNESS,
        )
    }
}
