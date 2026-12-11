package ru.ozero.enginebyedpi.strategy

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EvolutionLifecycleEdgesTest {
    @TempDir lateinit var root: File
    private val pool = GenePool(listOf("-K"))
    private val plugin = mockk<EnginePlugin>(relaxUnitFun = true)

    private fun engine(
        memory: GeneMemory? = null,
        sites: List<String> = emptyList(),
        probe: SocksProbeClient = mockk(),
    ) = EvolutionEngine(
        byeDpiEngine = plugin,
        probeFactory = { _, _ -> probe },
        pool = pool,
        evolver = StrategyEvolver(pool),
        sites = sites,
        settings = EvolutionEngine.EvolutionSettings(
            populationSize = 4,
            maxGenerations = 10,
            initialSeedRatio = 1.0,
            initialMemoryRatio = 0.0,
            targetFitness = 0.01,
        ),
        memory = memory,
        random = Random(23),
    )

    @Test
    fun cancellationDuringFirstEvaluationSkipsRemainingCallbacksAndStopsAfterCurrentGeneration() = runTest {
        val history = mutableListOf<EvolutionEngine.GenerationResult>()
        val started = mutableListOf<Int>()
        val job = launch {
            engine().evolve(
                seedStrategies = List(4) { "-K" },
                onGeneration = history::add,
                onChromosomeEval = { index, _, _ ->
                    started += index
                    cancel()
                },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(0), started)
        assertEquals(1, history.single().generation)
        assertEquals(List(4) { 0.0 }, history.single().population.map { it.second })
        coVerify(exactly = 0) { plugin.start(any(), any()) }
    }

    @Test
    fun mixedProbeResponsesExcludeOutOfRangeHttpCodesFromAverageLatency() = runTest {
        val probe = object : SocksProbeClient {
            override suspend fun probe(site: String): ProbeResult = when (site) {
                "ok" -> ProbeResult(site, true, 0)
                "headers" -> ProbeResult(site, false, 200, responseCode = 599)
                "invalid" -> ProbeResult(site, false, 99000, responseCode = 600)
                else -> error("probe interrupted")
            }
        }
        val subject = engine(sites = listOf("ok", "headers", "invalid", "broken"), probe = probe)
        coEvery { plugin.start(any(), any()) } returns StartResult.Success(socksPort = 1234)
        val history = mutableListOf<EvolutionEngine.GenerationResult>()
        subject.evolve(List(4) { "-K" }, history::add)
        val result = history.single()
        assertEquals(0.25, result.bestSuccessRate)
        val headersScore = subject.computeProbeScore(ProbeResult("headers", false, 200, responseCode = 599))
        assertEquals(subject.computeFitness((1 + headersScore) / 4, 100.0), result.bestFitness, 1e-10)
        coVerify(exactly = 1) { plugin.start(any(), any()) }
        coVerify(exactly = 1) { plugin.stop() }
    }

    @Test
    fun rebuildingAfterLossOfAllSurvivorsFillsPopulationWithAndWithoutStoredHistory() {
        val empty = GeneMemory(root.resolve("empty"))
        val learned = GeneMemory(root.resolve("learned")).apply { record(listOf("-K"), 0.8) }
        for (history in listOf(null, empty, learned)) {
            val subject = engine(history)
            val recovered = population(subject, "buildNextGeneration", emptyList<Chromosome>(), 0.25f)
            assertPoolOnly(recovered)
        }
    }

    @Test
    fun seedInjectionPreservesEachFreshSeedAndFillsMissingPositionsWithoutElites() {
        val subject = engine()
        val seeds = listOf("-S", "-Y")
        val recovered = population(subject, "buildSeedInjection", emptyList<Chromosome>(), seeds, 0.25f)
        assertEquals(4, recovered.size)
        assertEquals(seeds.toSet(), recovered.take(2).map { it.toCommand() }.toSet())
        assertPoolOnly(recovered.drop(2), expectedSize = 2)
    }

    @Test
    fun diverseGenerationUsesLearnedPoolForExplorationAndRetainsElites() {
        val learned = GeneMemory(root.resolve("learned")).apply { record(listOf("-K"), 1.0) }
        val elite = parseChromosome("-S")
        for (history in listOf(learned, GeneMemory(root.resolve("empty")))) {
            val result = population(engine(history), "buildDiverseGeneration", listOf(elite), 0.25f)
            assertEquals(4, result.size)
            assertEquals(elite, result.first())
            assertPoolOnly(result.drop(1).take(1), expectedSize = 1)
        }
    }

    private fun assertPoolOnly(result: List<Chromosome>, expectedSize: Int = 4) {
        assertEquals(expectedSize, result.size)
        result.forEach { chromosome ->
            assertTrue(chromosome.size in 5..12)
            assertEquals(setOf("-K"), chromosome.map { it.token }.toSet())
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun population(engine: EvolutionEngine, name: String, vararg args: Any): List<Chromosome> {
        val method = EvolutionEngine::class.java.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return method.invoke(engine, *args) as List<Chromosome>
    }

    @Test
    fun emptyMemoryImportPreservesLearnedScoresAndDoesNotReplacePersistedData() {
        val file = root.resolve("scores")
        val memory = GeneMemory(file)
        repeat(10) { memory.record(listOf("-K"), 0.75) }
        memory.save()
        val persisted = file.readText()
        memory.importRawJson("{}")
        assertEquals(persisted, file.readText())
        assertTrue(memory.hasData())
    }

    @Test
    fun standaloneSwitchesAreAcceptedButUnsupportedShortFormsAreRejected() {
        for (flag in listOf("-K", "-S", "-Y", "-Ktu")) {
            assertTrue(ByeDpiArgvValidator.isValid(flag), flag)
        }
        for (flag in listOf("-Sx", "-Yx", "-Kx", "-M", "-Q")) {
            assertFalse(ByeDpiArgvValidator.isValid(flag), flag)
        }
    }

    @Test
    fun cancellationAfterValidBaselinePreventsReductionFromStartingExtraSessions() = runTest {
        val probe = object : SocksProbeClient {
            override suspend fun probe(site: String) = ProbeResult(site, true, 1)
        }
        val subject = engine(sites = listOf("ok"), probe = probe)
        coEvery { plugin.start(any(), any()) } returns StartResult.Success(socksPort = 1234)
        val history = mutableListOf<EvolutionEngine.GenerationResult>()
        val command = "-K -S -Y"
        val job = launch {
            subject.evolve(
                seedStrategies = List(4) { command },
                onGeneration = history::add,
                onCommandEvaluated = { cancel() },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(command, history.single().best.toCommand())
        assertEquals(1.0, history.single().bestSuccessRate)
        coVerify(exactly = 1) { plugin.start(any(), any()) }
        coVerify(exactly = 1) { plugin.stop() }
    }
}
