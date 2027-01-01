package binaries

import org.assertj.core.api.Assertions.assertThat
import org.jacoco.core.analysis.Analyzer
import org.jacoco.core.analysis.CoverageBuilder
import org.jacoco.core.data.ExecutionDataStore
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

class JacocoKotlinFiltersTest {
    private class Dispatch {
        companion object {
            @JvmStatic
            fun choose(available: Boolean): String = if (available) "online" else "offline"
        }
    }

    private object Direct {
        @JvmStatic
        fun choose(available: Boolean): String = if (available) "yes" else "no"
    }

    @Test
    fun `only the compiler bridge disappears from uncovered code`() {
        val owner = Dispatch::class.java
        val bridge = owner.getDeclaredMethod("choose", java.lang.Boolean.TYPE)
        assertThat(Modifier.isStatic(bridge.modifiers)).isTrue()

        val coverage = CoverageBuilder()
        val analyzer = Analyzer(ExecutionDataStore(), coverage)
        val authored = listOf(Dispatch.Companion::class.java, Direct::class.java)
        for (type in authored + owner) {
            val path = type.name.replace('.', '/') + ".class"
            requireNotNull(type.classLoader.getResourceAsStream(path)).use {
                analyzer.analyzeClass(it, path)
            }
        }

        val owners = coverage.classes.filter { cls -> cls.methods.any { it.name == "choose" } }
        assertThat(owners.map { it.name }).containsExactlyInAnyOrderElementsOf(
            authored.map { it.name.replace('.', '/') },
        )
        owners.forEach { cls ->
            val branches = cls.methods.single { it.name == "choose" }.branchCounter
            assertThat(branches.totalCount).isEqualTo(2)
            assertThat(branches.missedCount).isEqualTo(2)
        }
    }
}
