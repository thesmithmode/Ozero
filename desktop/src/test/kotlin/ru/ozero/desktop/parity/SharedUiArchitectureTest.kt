package ru.ozero.desktop.parity

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipInputStream
import kotlin.io.path.extension
import kotlin.io.path.readText
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The snapshot is existing debt, not permission to introduce further platform UI. */
private const val BASELINE = "7302bbe4b0ecd84f33998b18fdb13de8e6393ff9"
private const val DESKTOP = "desktop/src/main/kotlin/"
private const val SHARED = "shared-ui/src/main/kotlin/"
private const val RESOURCES = "desktop/src/main/resources/"

private data class Snapshot(val kotlin: Map<String, String>, val resources: Map<String, String>)

private class UiGuard(private val factory: KtPsiFactory) {
    private fun parse(sources: Map<String, String>): Map<String, KtFile> =
        sources.mapValues { (path, text) -> factory.createFile(path.substringAfterLast('/'), text) }

    private inline fun <reified T : PsiElement> children(element: PsiElement): Collection<T> =
        PsiTreeUtil.findChildrenOfType(element, T::class.java)

    private fun screens(files: Map<String, KtFile>, shared: Boolean = false): List<String> =
        files.values.flatMap { file ->
            children<KtNamedFunction>(file).filter { function ->
                val name = function.name
                (name?.endsWith("Screen") == true || shared && name != null && name in canonicalHosts) &&
                    function.annotationEntries.any { it.shortName?.asString() == "Composable" }
            }.mapNotNull { it.name }
        }

    private fun literalValues(files: Map<String, KtFile>): Set<String> = files.values.flatMap { file ->
        children<KtStringTemplateExpression>(file).map { it.text }
    }.toSet()

    private fun textLiterals(files: Map<String, KtFile>): Set<String> = files.values.flatMap { file ->
        children<KtCallExpression>(file).filter { it.calleeExpression?.text == "Text" }.flatMap { call ->
            call.valueArguments.mapNotNull { argument ->
                (argument.getArgumentExpression() as? KtStringTemplateExpression)?.text
            }
        }
    }.toSet()

    // These are the existing shared whole-screen hosts. Individual shared controls are not routes.
    private val canonicalHosts = setOf("CompactHomeLayout", "RegularHomeLayout", "WarpMasqueTransportSelector")

    // Preserve each already established direct connection from a desktop host to a shared screen.
    private fun sharedRoutes(desktop: Map<String, KtFile>, shared: Map<String, KtFile>): Set<String> {
        val canonical = screens(shared, shared = true).toSet()
        return desktop.values.flatMap { file ->
            val imported = file.importDirectives.mapNotNull { it.importedFqName?.asString() }
                .filter { it.substringAfterLast('.') in canonical }.map { it.substringAfterLast('.') }.toSet()
            children<KtNamedFunction>(file).flatMap { function ->
                children<KtCallExpression>(function).mapNotNull { call ->
                    val name = call.calleeExpression?.text
                    if (name != null && name in imported) "${function.name}:$name" else null
                }
            }
        }.toSet()
    }

    private fun resourceEntries(resources: Map<String, String>): Set<String> = resources.flatMap { (path, content) ->
        val properties = Properties()
        properties.load(content.reader())
        properties.stringPropertyNames().map { key -> "$path:$key=${properties.getProperty(key)}" }
    }.toSet()

    private data class Facts(
        val screens: Map<String, Int>,
        val literals: Set<String>,
        val textLiterals: Set<String>,
        val routes: Set<String>,
        val resources: Set<String>,
    )

    private fun facts(snapshot: Snapshot): Facts {
        val desktop = parse(snapshot.kotlin.filterKeys { it.startsWith(DESKTOP) })
        val shared = parse(snapshot.kotlin.filterKeys { it.startsWith(SHARED) })
        return Facts(
            screens(desktop).groupingBy { it }.eachCount(),
            literalValues(desktop) + literalValues(shared),
            textLiterals(desktop),
            sharedRoutes(desktop, shared),
            resourceEntries(snapshot.resources),
        )
    }

    fun violations(before: Snapshot, after: Snapshot): List<String> {
        val old = facts(before)
        val current = facts(after)
        val violations = mutableListOf<String>()
        current.screens.forEach { (name, count) ->
            if (count > (old.screens[name] ?: 0)) violations += "new desktop screen: $name"
        }
        (current.textLiterals - old.literals).forEach { violations += "new desktop Text literal: $it" }
        (current.resources - old.resources).forEach { violations += "new or changed resource: $it" }
        (old.routes - current.routes).forEach { violations += "removed shared screen connection: $it" }
        return violations.sorted()
    }

}

class SharedUiArchitectureTest {
    private fun <T> withGuard(block: (UiGuard) -> T): T {
        val disposable = Disposer.newDisposable()
        return try {
            val environment = KotlinCoreEnvironment.createForProduction(
                disposable, CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES,
            )
            block(UiGuard(KtPsiFactory(environment.project, false)))
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun baseline(): Snapshot {
        val process = ProcessBuilder(
            "git", "archive", "--format=zip", BASELINE,
            "desktop/src/main/kotlin", "shared-ui/src/main/kotlin",
            "desktop/src/main/resources/desktop-ui_ru.properties",
        ).directory(Path.of("..").toFile()).start()
        val kotlin = mutableMapOf<String, String>()
        val resources = mutableMapOf<String, String>()
        ZipInputStream(process.inputStream).use { archive ->
            while (true) {
                val entry = archive.nextEntry ?: break
                if (!entry.isDirectory && (entry.name.endsWith(".kt") || entry.name.endsWith(".properties"))) {
                    val text = archive.readBytes().toString(Charsets.UTF_8)
                    if (entry.name.endsWith(".kt")) kotlin[entry.name] = text else resources[entry.name] = text
                }
                archive.closeEntry()
            }
        }
        val error = process.errorStream.bufferedReader(Charsets.UTF_8).readText()
        check(process.waitFor() == 0) { "Could not read UI baseline $BASELINE: $error" }
        return Snapshot(kotlin, resources)
    }

    private fun current(): Snapshot {
        val root = Path.of("..").toAbsolutePath().normalize()
        fun read(prefix: String, extension: String): Map<String, String> {
            val directory = root.resolve(prefix)
            if (!Files.exists(directory)) return emptyMap()
            return Files.walk(directory).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.extension == extension }.toList()
                    .associate { root.relativize(it).toString().replace('\\', '/') to it.readText() }
            }
        }
        return Snapshot(read(DESKTOP, "kt") + read(SHARED, "kt"), read(RESOURCES, "properties"))
    }

    @Test
    fun `desktop ui stays within shared screen baseline`() = withGuard { guard ->
        val violations = guard.violations(baseline(), current())
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    @Test
    fun `standalone desktop screen is rejected`() = withGuard { guard ->
        val old = Snapshot(emptyMap(), emptyMap())
        val changed = Snapshot(mapOf("${DESKTOP}New.kt" to "@Composable fun NewScreen() {}"), emptyMap())
        assertTrue(guard.violations(old, changed).any { it.contains("new desktop screen") })
    }

    @Test
    fun `new literal in an existing screen is rejected`() = withGuard { guard ->
        val path = "${DESKTOP}Existing.kt"
        val old = Snapshot(mapOf(path to "@Composable fun ExistingScreen() { Text(\"Old\") }"), emptyMap())
        val changed = Snapshot(
            mapOf(path to "@Composable fun ExistingScreen() { Text(\"New explanation\") }"), emptyMap(),
        )
        assertTrue(guard.violations(old, changed).any { it.contains("new desktop Text literal") })
    }

    @Test
    fun `new resource is rejected`() = withGuard { guard ->
        val old = Snapshot(emptyMap(), mapOf("${RESOURCES}desktop-ui_ru.properties" to "old=Old"))
        val changed = old.copy(resources = mapOf("${RESOURCES}desktop-ui_ru.properties" to "old=Old\nnew=New"))
        assertTrue(guard.violations(old, changed).any { it.contains("new or changed resource") })
    }

    @Test
    fun `replacing a shared screen connection is rejected`() = withGuard { guard ->
        val desktop = "${DESKTOP}Host.kt"
        val shared = "${SHARED}Shared.kt"
        val old = Snapshot(mapOf(
            shared to "package shared\n@Composable fun CanonicalScreen() {}",
            desktop to "import shared.CanonicalScreen\nfun Host() { CanonicalScreen() }",
        ), emptyMap())
        val changed = old.copy(kotlin = old.kotlin + (desktop to "fun Host() { OtherScreen() }"))
        assertTrue(guard.violations(old, changed).any { it.contains("removed shared screen connection") })
    }
}
