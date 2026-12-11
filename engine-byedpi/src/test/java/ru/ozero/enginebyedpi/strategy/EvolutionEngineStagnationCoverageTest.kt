package ru.ozero.enginebyedpi.strategy

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EvolutionEngineStagnationCoverageTest {
    @Test
    fun `stagnant plateau explores diverse genes then injects mutated survivors without seeds`() = runTest {
        val pool = GenePool(listOf("-K -An -s2 -d1", "-Ku -a1 -An"))
        val engine = EvolutionEngine(
            byeDpiEngine = AlwaysSucceedEngine(),
            probeFactory = { _, _ -> AlwaysFailProbe() },
            evolver = StrategyEvolver(pool),
            pool = pool,
            sites = listOf("probe.example"),
            settings = EvolutionEngine.EvolutionSettings(
                populationSize = 4,
                maxGenerations = 20,
                targetFitness = 1.0,
                initialSeedRatio = 0.0,
                initialMemoryRatio = 0.0,
                explorationRate = 0.0,
                survivorExplorationRate = 0.25,
            ),
            random = Random(31),
        )
        val generations = mutableListOf<EvolutionEngine.GenerationResult>()

        val best = engine.evolve(seedStrategies = emptyList(), onGeneration = { generations += it })

        assertTrue(best.isNotEmpty())
        assertTrue(generations.any { it.generation == 3 && it.stagnationCount == 2 })
        assertTrue(generations.any { it.generation == 6 && it.stagnationCount == 5 })
        assertEquals(11, generations.size, "the unchanged fitness plateau should stop at the stagnation threshold")
        assertTrue(generations.all { it.population.size == 4 })
    }
}
