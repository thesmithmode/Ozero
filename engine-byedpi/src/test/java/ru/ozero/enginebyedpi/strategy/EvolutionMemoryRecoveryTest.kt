package ru.ozero.enginebyedpi.strategy

import java.io.File
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EvolutionMemoryRecoveryTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun tinyPopulationCanRepopulateAfterLosingAllSurvivorsWithOrWithoutPriorEvidence() = runTest {
        val pool = GenePool(listOf("-K"))
        for (prior in listOf(null, 0, 60)) {
            val file = File(directory, "memory-$prior.json")
            val memory = prior?.let { trials ->
                GeneMemory(file).apply { repeat(trials) { record(listOf("-K"), 0.5) } }
            }
            val settings = EvolutionEngine.EvolutionSettings(
                populationSize = 3,
                eliteCount = 0,
                maxGenerations = 16,
                targetFitness = 1.0,
                survivorExplorationRate = 0.0,
            )
            val engine = EvolutionEngine(
                byeDpiEngine = AlwaysSucceedEngine(),
                probeFactory = { _, _ -> AlwaysFailProbe() },
                evolver = StrategyEvolver(pool),
                pool = pool,
                sites = listOf("probe.example"),
                settings = settings,
                memory = memory,
                random = Random(31),
            )
            val generations = mutableListOf<EvolutionEngine.GenerationResult>()
            val winner = engine.evolve(emptyList(), onGeneration = { generations += it })
            assertEquals((0..8).toList(), generations.map { it.stagnationCount })
            assertTrue(winner.isNotEmpty())
            for (generation in generations) {
                assertEquals(3, generation.population.size)
                assertEquals(winner, generation.best)
                assertEquals(0.0, generation.bestFitness)
                for ((genes, score) in generation.population) {
                    assertTrue(genes.isNotEmpty() && genes.all { it.token == "-K" })
                    assertEquals(0.0, score)
                }
            }
            if (prior == null) {
                assertFalse(file.exists())
            } else {
                val total = generations.sumOf { generation -> generation.population.sumOf { it.first.size } }
                val evidence = JSONObject(file.readText()).getJSONObject("-K")
                assertEquals((prior + total).toDouble(), evidence.getDouble("trials"))
                assertEquals(prior * 0.5, evidence.getDouble("wins"))
                val restored = GeneMemory(file).apply { load() }
                assertTrue(restored.isRich())
            }
        }
    }

    @Test
    fun mixedAgeImportDropsExpiredEvidenceFromExportAndRevivesItOnNewObservation() {
        val file = File(directory, "history.json")
        val memory = GeneMemory(file)
        val now = System.currentTimeMillis()
        val stale = now - 30L * 86_400_000L
        memory.importRawJson(
            """{"old":{"trials":1,"wins":1,"lastMs":$stale},"new":{"trials":5,"wins":2,"lastMs":$now}}""",
        )
        val exported = JSONObject(assertNotNull(memory.rawJson()))
        assertFalse(exported.has("old"))
        assertTrue(exported.has("new"))
        memory.save()
        assertFalse(JSONObject(file.readText()).has("old"))
        memory.record(listOf("old"), 0.0)
        val recovered = JSONObject(assertNotNull(memory.rawJson())).getJSONObject("old")
        assertTrue(recovered.getDouble("trials") in 1.20..1.22)
        assertTrue(recovered.getDouble("wins") in 0.20..0.22)
        memory.save()
        assertTrue(JSONObject(file.readText()).has("old"))
    }

    @Test
    fun invalidStorageDirectoryDoesNotInterruptInMemoryScoringOrSubsequentSave() {
        val file = File(directory, "absent/memory.json")
        val memory = GeneMemory(file)
        memory.record(listOf("first"), 0.75)
        memory.save()
        assertFalse(file.exists())
        assertTrue(memory.hasData())
        assertTrue(file.parentFile!!.mkdirs())
        memory.record(listOf("second"), 0.25)
        memory.save()
        val saved = JSONObject(file.readText())
        assertEquals(0.75, saved.getJSONObject("first").getDouble("wins"))
        assertEquals(0.25, saved.getJSONObject("second").getDouble("wins"))
    }
}
