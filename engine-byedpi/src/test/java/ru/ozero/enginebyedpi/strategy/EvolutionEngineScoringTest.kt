package ru.ozero.enginebyedpi.strategy

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EvolutionEngineScoringTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `partial HTTP results contribute latency and score while transport failures count only against score`() =
        runTest {
            val probe = object : SocksProbeClient {
                override suspend fun probe(site: String): ProbeResult = when (site) {
                    "success" -> ProbeResult(site, true, 100)
                    "headers" -> ProbeResult(site, false, 200, responseCode = 100)
                    "body" -> ProbeResult(site, false, 300, responseCode = 599, actualLength = 1)
                    "outside" -> ProbeResult(site, false, 9999, responseCode = 600)
                    "missing" -> ProbeResult(site, false, 9999)
                    else -> throw IOException("offline")
                }
            }
            val pool = GenePool(listOf("-K"))
            val engine = EvolutionEngine(
                byeDpiEngine = AlwaysSucceedEngine(),
                probeFactory = { _, _ -> probe },
                evolver = StrategyEvolver(pool),
                pool = pool,
                sites = listOf("success", "headers", "body", "outside", "missing", "offline"),
                settings = EvolutionEngine.EvolutionSettings(
                    populationSize = 1,
                    maxGenerations = 1,
                    successRateExponent = 1.0,
                    latencyClampMs = 1000.0,
                ),
            )
            val results = mutableListOf<EvolutionEngine.GenerationResult>()

            engine.evolve(listOf("-K"), results::add)

            val result = results.single()
            assertEquals(1.0 / 6, result.bestSuccessRate)
            assertEquals((1.0 + 0.3 + 0.6) / 6 * 0.8, result.bestFitness, 1e-10)
        }

    @Test
    fun `empty seeds skip launch and notifications while repeated commands share evaluations`() = runTest {
        val native = CountingEngine()
        val seeds = listOf(" ", "-K", "-K", "-K -An")
        val pool = GenePool(seeds)
        val engine = EvolutionEngine(
            byeDpiEngine = native,
            probeFactory = { _, _ -> AlwaysSucceedProbe() },
            evolver = StrategyEvolver(pool),
            pool = pool,
            sites = listOf("probe.example"),
            settings = EvolutionEngine.EvolutionSettings(
                populationSize = seeds.size,
                initialSeedRatio = 1.0,
                maxGenerations = 1,
            ),
            random = Random(21),
        )
        val visited = mutableListOf<String>()
        val evaluated = mutableListOf<String>()

        engine.evolve(
            seeds,
            onGeneration = { assertEquals(0.0, it.population.single { pair -> pair.first.isEmpty() }.second) },
            onChromosomeEval = { _, _, command -> visited += command },
            onCommandEvaluated = { evaluated += it },
        )

        assertEquals(seeds.map { it.trim() }.sorted(), visited.sorted())
        assertEquals(visited.filter { it.isNotBlank() }, evaluated)
        assertEquals(2, native.startCount)
        assertEquals(native.startCount, native.stopCount)
    }

    @Test
    fun `slightly slower simplified command within tolerance does not replace fitter baseline`() = runTest {
        val native = CountingEngine()
        val seed = "-K -An"
        val pool = GenePool(listOf(seed))
        val engine = EvolutionEngine(
            byeDpiEngine = native,
            probeFactory = { _, _ ->
                object : SocksProbeClient {
                    override suspend fun probe(site: String) = ProbeResult(site, true, native.startCount.toLong())
                }
            },
            evolver = StrategyEvolver(pool),
            pool = pool,
            sites = listOf("probe.example"),
            settings = EvolutionEngine.EvolutionSettings(populationSize = 1, maxGenerations = 1),
        )

        val best = engine.evolve(listOf(seed), onGeneration = {})

        assertEquals(seed, best.toCommand())
        assertEquals(2, native.startCount)
        assertEquals(2, native.stopCount)
    }

    @Test
    fun `stagnation with learned and empty memory preserves population size and the best command`() = runTest {
        for (seed in listOf("-K", "")) {
            val memory = GeneMemory(File(temp, "scores-${seed.length}.json"))
            val pool = GenePool(listOf("-K", "-An"))
            val engine = EvolutionEngine(
                byeDpiEngine = AlwaysSucceedEngine(),
                probeFactory = { _, _ -> AlwaysFailProbe() },
                evolver = StrategyEvolver(pool),
                pool = pool,
                sites = listOf("probe.example"),
                settings = EvolutionEngine.EvolutionSettings(
                    populationSize = 4,
                    maxGenerations = 12,
                    initialSeedRatio = 1.0,
                    eliteCount = 1,
                ),
                memory = memory,
                random = Random(22),
            )
            val results = mutableListOf<EvolutionEngine.GenerationResult>()

            val best = engine.evolve(List(4) { seed }, results::add)

            assertEquals(seed, best.toCommand())
            assertEquals((0..6).toList(), results.map { it.stagnationCount })
            assertTrue(
                results.all { result ->
                    result.population.size == 4 && result.population.any { it.first == best }
                },
            )
            assertTrue(memory.hasData())
        }
    }

    @Test
    fun `zero target length and blank subsequence sources preserve a complete option block`() {
        val pool = GenePool(listOf("-a 1"))
        val memory = GeneMemory(File(temp, "pool.json"))
        val expected = parseChromosome("-a 1")

        assertEquals(expected, pool.randomChromosome(0..0, Random(5)))
        assertEquals(expected, pool.weightedRandomChromosome(memory, 0..0, Random(5)))
        assertEquals(expected, pool.randomSubsequence(listOf("  "), 2, 2, Random(5)))
        assertEquals(expected, StrategyEvolver(pool).insert(emptyList(), Random(5)))
    }

    @Test
    fun `aged evidence drops out of both exported and persisted scores`() {
        val file = File(temp, "memory.json")
        val memory = GeneMemory(file)
        memory.record(listOf("-K"), 1.0)
        memory.importRawJson("{}")
        assertTrue(memory.hasData())

        memory.importRawJson("""{"-An":{"wins":1,"trials":1,"lastMs":0}}""")
        memory.save()

        assertEquals("{}", memory.rawJson())
        assertEquals("{}", file.readText())
        val restored = GeneMemory(file).apply { load() }
        assertTrue(!restored.hasData())
    }
}
