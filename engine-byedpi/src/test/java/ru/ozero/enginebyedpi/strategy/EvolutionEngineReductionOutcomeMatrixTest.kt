package ru.ozero.enginebyedpi.strategy

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class EvolutionEngineReductionOutcomeMatrixTest {
    @Test
    fun `reduction keeps the successful baseline when every simplified candidate regresses`() = runTest {
        val seed = "-K -An -s2 -d1 -a1"
        val pool = GenePool(listOf(seed))
        val probeCalls = AtomicInteger()
        val engine = EvolutionEngine(
            byeDpiEngine = CountingEngine(),
            probeFactory = { _, _ ->
                object : SocksProbeClient {
                    override suspend fun probe(site: String): ProbeResult {
                        return if (probeCalls.getAndIncrement() == 0) {
                            ProbeResult(site = site, success = true, durationMs = 1)
                        } else {
                            ProbeResult(site = site, success = false, durationMs = 1)
                        }
                    }
                }
            },
            evolver = StrategyEvolver(pool),
            pool = pool,
            sites = listOf("probe.example"),
            settings = EvolutionEngine.EvolutionSettings(
                populationSize = 1,
                maxGenerations = 1,
                targetFitness = 1.01,
                initialSeedRatio = 1.0,
                initialMemoryRatio = 0.0,
                maxReductionEvaluations = 8,
            ),
        )
        val generations = mutableListOf<EvolutionEngine.GenerationResult>()

        val best = engine.evolve(seedStrategies = listOf(seed), onGeneration = generations::add)

        assertEquals(seed, best.toCommand())
        assertEquals(seed, generations.single().best.toCommand())
        assertTrue(probeCalls.get() > 1, "reduction should evaluate simplified candidates after the baseline")
    }
}
