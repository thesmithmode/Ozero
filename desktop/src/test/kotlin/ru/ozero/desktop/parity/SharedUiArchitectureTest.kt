package ru.ozero.desktop.parity

import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.zip.ZipInputStream
import kotlin.io.path.extension
import kotlin.io.path.readText
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The snapshot is existing debt, not permission to introduce further platform UI. */
private const val BASELINE = "a794968555bf555b9b9dd05c14a762094b68e108"
private const val ANDROID = "app/src/main/java/"
private const val DESKTOP = "desktop/src/main/kotlin/"
private const val SHARED = "shared-ui/src/main/kotlin/"
private const val RESOURCES = "desktop/src/main/resources/"

private data class Snapshot(val kotlin: Map<String, String>, val resources: Map<String, String>)
private data class RequiredRoute(val path: String, val host: String, val target: String)

private val homeRoutes = listOf(
    RequiredRoute(
        "${ANDROID}ru/ozero/app/ui/MainScreen.kt", "ExpertMainContent", "ru.ozero.app.ui.components.SharedHomeScreen",
    ),
    RequiredRoute(
        "${DESKTOP}ru/ozero/desktop/DesktopHomeScreen.kt", "HomePage", "ru.ozero.app.ui.components.SharedHomeScreen",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt", "SharedHomeScreen",
        "ru.ozero.app.ui.components.CompactHomeLayout",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt", "SharedHomeScreen",
        "ru.ozero.app.ui.components.RegularHomeLayout",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt", "CompactHomeLayout",
        "ru.ozero.app.ui.components.HomeCards",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt", "RegularHomeLayout",
        "ru.ozero.app.ui.components.HomeCards",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt", "HomeCards",
        "ru.ozero.app.ui.components.HomeStatusCards",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/components/HomeStatus.kt", "HomeStatusCards",
        "ru.ozero.app.ui.components.HomeIpCard",
    ),
)

private fun warpRoutes(): List<RequiredRoute> {
    val engines = "ru.ozero.app.ui.settings.engines."
    val shared = "${SHARED}ru/ozero/app/ui/settings/engines/"
    val profile = shared + "WarpProfileScreen.kt"
    return listOf(
        RequiredRoute(profile, "WarpProfileScreen", engines + "WarpEditScreen"),
        RequiredRoute(profile, "WarpProfileScreen", engines + "WarpInfoDialog"),
        RequiredRoute(profile, "WarpProfileScreen", engines + "WarpScreenContent"),
        RequiredRoute(profile, "WarpProfileScreen", engines + "WarpProfileListContent"),
        RequiredRoute(shared + "WarpEditScreen.kt", "WarpEditScreen", engines + "WarpEditorFields"),
        RequiredRoute(
            "${ANDROID}ru/ozero/app/ui/settings/engines/WarpMasqueSettingsScreen.kt",
            "WarpMasqueSettingsScreen",
            engines + "WarpMasqueSettingsContent",
        ),
        RequiredRoute(
            "${DESKTOP}ru/ozero/desktop/DesktopWarpTransportSettings.kt",
            "AppSettingsWarpTransports",
            engines + "WarpMasqueSettingsContent",
        ),
    )
}

private val fptnRoutes = listOf(
    RequiredRoute(
        "${ANDROID}ru/ozero/app/ui/settings/engines/FptnEngineSettingsScreen.kt",
        "FptnEngineSettingsScreen",
        "ru.ozero.app.ui.settings.engines.FptnSharedScreen",
    ),
    RequiredRoute(
        "${DESKTOP}ru/ozero/desktop/settings/FptnDesktopSettingsScreen.kt",
        "FptnDesktopSettingsScreen",
        "ru.ozero.app.ui.settings.engines.FptnSharedScreen",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/settings/engines/FptnSharedScreen.kt",
        "FptnSharedScreen",
        "ru.ozero.app.ui.settings.engines.FptnSettingsContent",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/settings/engines/FptnSharedScreen.kt",
        "FptnSharedScreen",
        "ru.ozero.app.ui.settings.engines.FptnSniContent",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/settings/engines/FptnSettingsContent.kt",
        "FptnSettingsContent",
        "ru.ozero.app.ui.settings.engines.FptnTokenCard",
    ),
    RequiredRoute(
        "${SHARED}ru/ozero/app/ui/settings/engines/FptnSettingsContent.kt",
        "FptnSettingsContent",
        "ru.ozero.app.ui.settings.engines.FptnServersCard",
    ),
)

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

    private val layoutCalls = setOf(
        "Box", "Column", "Row", "LazyColumn", "LazyRow", "Scaffold", "Surface", "Card", "Text",
        "Button", "TextButton", "OutlinedButton", "IconButton", "TextField", "OutlinedTextField",
    )

    private fun compositors(files: Map<String, KtFile>): List<String> = files.flatMap { (path, file) ->
        children<KtNamedFunction>(file).filter { function ->
            // Linux polkit prompts require a platform-specific credential surface.
            !(
                path == "${DESKTOP}ru/ozero/desktop/LinuxAuthOverlay.kt" &&
                    function.name == "LinuxAuthOverlayContent"
                ) &&
                function.annotationEntries.any { it.shortName?.asString() == "Composable" } &&
                children<KtCallExpression>(function).any { call ->
                    val isDialogHelper =
                        path == "${DESKTOP}ru/ozero/desktop/settings/SingboxProfileSettingsScreen.kt" &&
                            function.name in setOf(
                                "DesktopSingboxDialogs", "DesktopSingboxProfileDialog", "DesktopSingboxStatusDialog",
                            )
                    val inDialog = generateSequence(call.parent) { it.parent }.takeWhile { it != function }
                        .filterIsInstance<KtCallExpression>()
                        .any { it.calleeExpression?.text == "AlertDialog" }
                    call.calleeExpression?.text in layoutCalls && !(isDialogHelper && inDialog)
                }
        }.mapNotNull { it.name }
    }

    private fun literalValues(files: Map<String, KtFile>): Set<String> = files.values.flatMap { file ->
        children<KtStringTemplateExpression>(file).map { it.text }
    }.toSet()

    private fun textLiterals(files: Map<String, KtFile>): Set<String> = files.values.flatMap { file ->
        val properties = children<KtProperty>(file).mapNotNull { property ->
            val name = property.name
            val value = property.initializer as? KtStringTemplateExpression
            if (value == null || name == null) null else name to value.text
        }.toMap()
        val resourceKeys = children<KtCallExpression>(file)
            .filter { it.calleeExpression?.text == "desktopString" }
            .flatMap { children<KtStringTemplateExpression>(it).map { literal -> literal.text } }.toSet()
        children<KtCallExpression>(file).filter { it.calleeExpression?.text == "Text" }.flatMap { call ->
            call.valueArguments.flatMap arguments@{ argument ->
                val expression = argument.getArgumentExpression() ?: return@arguments emptyList()
                if (expression is KtStringTemplateExpression) return@arguments listOf(expression.text)
                if (expression is KtCallExpression && expression.calleeExpression?.text == "desktopString") {
                    return@arguments emptyList()
                }
                (children<KtStringTemplateExpression>(expression).map { it.text } - resourceKeys) +
                    listOfNotNull(properties[expression.text])
            }
        }
    }.toSet()

    // These are the existing shared whole-screen hosts. Individual shared controls are not routes.
    private val canonicalHosts = setOf(
        "CompactHomeLayout", "RegularHomeLayout", "WarpMasqueTransportSelector", "SettingsScreenRenderer",
    )

    // Preserve each already established direct connection from a desktop host to a shared screen.
    private fun sharedRoutes(desktop: Map<String, KtFile>, shared: Map<String, KtFile>): Set<String> {
        val canonicalNames = screens(shared, shared = true).toSet()
        val canonical = shared.values.flatMap { file ->
            children<KtNamedFunction>(file).mapNotNull { function ->
                val name = function.name
                if (name != null && name in canonicalNames) "${file.packageFqName.asString()}.$name" else null
            }
        }.toSet()
        val warpPackage = "ru.ozero.app.ui.settings.engines"
        val warpSelector = "$warpPackage.WarpMasqueTransportSelector"
        val warpWrapper = "$warpPackage.WarpMasqueSettingsContent"
        val functions = shared.values.filter { it.packageFqName.asString() == warpPackage }
            .flatMap { children<KtNamedFunction>(it) }
        fun calls(host: String, target: String) = functions.any { function ->
            function.name == host && children<KtCallExpression>(function).any { it.calleeExpression?.text == target }
        }
        val wrapperCallsSelector = calls("WarpMasqueSettingsContent", "WarpMasqueTransportSelector") ||
            (
                calls("WarpTransportHeader", "WarpMasqueTransportSelector") &&
                    listOf("WarpProfileScreen", "MasqueScreenContent").all {
                        calls("WarpMasqueSettingsContent", it) && calls(it, "WarpTransportHeader")
                    }
                )
        val homePackage = "ru.ozero.app.ui.components"
        val homeWrapper = "$homePackage.SharedHomeScreen"
        val homeLayouts = shared.values.filter { it.packageFqName.asString() == homePackage }
            .flatMap { source -> children<KtNamedFunction>(source) }
            .filter { it.name == "SharedHomeScreen" }
            .flatMap { children<KtCallExpression>(it) }
            .mapNotNull { it.calleeExpression?.text }
            .filter { it == "CompactHomeLayout" || it == "RegularHomeLayout" }
            .map { "$homePackage.$it" }.toSet()
        return desktop.flatMap { (path, file) ->
            val imported = file.importDirectives.mapNotNull { directive ->
                val fqName = directive.importedFqName?.asString()
                when {
                    fqName != null && fqName in canonical ->
                        (directive.aliasName ?: fqName.substringAfterLast('.')) to fqName
                    fqName == homeWrapper ->
                        (directive.aliasName ?: "SharedHomeScreen") to homeWrapper
                    fqName == warpWrapper && wrapperCallsSelector ->
                        (directive.aliasName ?: "WarpMasqueSettingsContent") to warpSelector
                    else -> null
                }
            }.toMap()
            children<KtNamedFunction>(file).flatMap { function ->
                children<KtCallExpression>(function).flatMap { call ->
                    val target = imported[call.calleeExpression?.text]
                    val targets = if (target == homeWrapper) homeLayouts + homeWrapper else setOfNotNull(target)
                    targets.map { "$path:${function.name}:$it" }
                }
            }
        }.toSet()
    }

    fun warpOwnership(snapshot: Snapshot): List<String> {
        val errors = mutableListOf<String>()
        parse(snapshot.kotlin).forEach { (path, file) ->
            val shared = path.startsWith(SHARED)
            children<KtNamedFunction>(file).forEach { function ->
                if (function.valueParameters.any { it.typeReference?.text?.contains("@Composable") == true }) {
                    errors += "platform UI slot in ${function.name}"
                }
                val calls = children<KtCallExpression>(function).mapNotNull { it.calleeExpression?.text }
                if (!shared && calls.any { it in layoutCalls || it == "WarpMasqueTransportSelector" }) {
                    errors += "platform renderer in ${function.name}"
                }
                val usesWrongSelector = calls.count { it == "ByeDpiModeSelector" } != 1 ||
                    calls.any { it == "SegmentedButton" || it == "SingleChoiceSegmentedButtonRow" }
                if (function.name == "WarpMasqueTransportSelector" && usesWrongSelector) {
                    errors += "transport must use the original mode selector once"
                }
            }
        }
        return errors
    }

    fun homeStatusOwnership(snapshot: Snapshot): List<String> {
        val files = parse(snapshot.kotlin)
        val shared = files["${SHARED}ru/ozero/app/ui/components/HomeLayout.kt"]
            ?: return listOf("missing shared home layout")
        val home = shared.declarations.filterIsInstance<KtNamedFunction>()
            .singleOrNull { it.name == "SharedHomeScreen" }
            ?: return listOf("missing shared home screen")
        val errors = mutableListOf<String>()
        val owners = files.flatMap { (path, file) ->
            file.declarations.filterIsInstance<KtNamedFunction>()
                .filter { it.name == "SharedHomeScreen" }.map { path }
        }
        if (owners != listOf("${SHARED}ru/ozero/app/ui/components/HomeLayout.kt")) {
            errors += "shared home screen must have one owner"
        }
        if (home.valueParameters.singleOrNull { it.name == "status" }?.typeReference?.text !=
            "HomeConnectionStatusModel"
        ) {
            errors += "home status must be data"
        }
        if (home.valueParameters.singleOrNull { it.name == "cards" }?.typeReference?.text != "HomeCardsModel") {
            errors += "home cards must be data"
        }
        val slots = home.valueParameters.filter { it.typeReference?.text?.contains("@Composable") == true }
        if (slots.map { it.name } != listOf("engineSelector")) errors += "only engine selector may be a slot"
        listOf("CompactHomeLayout", "RegularHomeLayout").forEach { layout ->
            val function = shared.declarations.filterIsInstance<KtNamedFunction>().singleOrNull { it.name == layout }
            val calls = function?.let {
                children<KtCallExpression>(it).mapNotNull { call ->
                    call.calleeExpression?.text
                }
            } ?: emptyList()
            listOf("HomeConnectionStatus", "HomePowerPlacement", "HomeCards", "HomeDockContent").forEach { target ->
                if (calls.count { it == target } != 1) errors += "$layout must render $target once"
            }
        }
        listOf(
            "${ANDROID}ru/ozero/app/ui/MainScreen.kt" to "ExpertMainContent",
            "${DESKTOP}ru/ozero/desktop/DesktopHomeScreen.kt" to "HomePage",
        ).forEach { (path, host) ->
            val file = files[path]
            val function = file?.declarations?.filterIsInstance<KtNamedFunction>()?.singleOrNull { it.name == host }
            val calls = function?.let {
                children<KtCallExpression>(it).mapNotNull { call ->
                    call.calleeExpression?.text
                }
            } ?: emptyList()
            if (calls.count { it == "SharedHomeScreen" } != 1 ||
                calls.any {
                    it in setOf(
                        "HomeConnectionStatus", "ConnectionStatus", "HomeStatusCards", "HomeCards", "HomeTrafficCard",
                    )
                }
            ) {
                errors += "platform bypasses shared home: $path"
            }
        }
        return errors
    }

    fun singboxAdapterLayoutCalls(snapshot: Snapshot): List<String> {
        val path = "${DESKTOP}ru/ozero/desktop/settings/DesktopSingboxMainAdapter.kt"
        val file = parse(snapshot.kotlin)[path] ?: return listOf("missing adapter")
        val main = children<KtNamedFunction>(file).firstOrNull { it.name == "DesktopSingboxMain" }
            ?: return listOf("missing DesktopSingboxMain")
        return children<KtCallExpression>(main).mapNotNull { it.calleeExpression?.text }
            .filter { it in layoutCalls || it == "AlertDialog" }
    }

    fun singboxHostLayoutOutsideDialogs(snapshot: Snapshot): List<String> {
        val path = "${DESKTOP}ru/ozero/desktop/settings/SingboxProfileSettingsScreen.kt"
        val file = parse(snapshot.kotlin)[path] ?: return listOf("missing host")
        val host = children<KtNamedFunction>(file).firstOrNull { it.name == "SingboxProfileSettingsScreen" }
            ?: return listOf("missing SingboxProfileSettingsScreen")
        val helpers = setOf(
            "DesktopSingboxDialogs", "DesktopSingboxProfileDialog", "DesktopSingboxStatusDialog",
            "SingboxEditorDialog", "SubscriptionDialogs",
        )
        val allowed = helpers + setOf("SingboxConfirmDialog", "SingboxSubscriptionEditorDialog")
        val localComposables = children<KtNamedFunction>(file).filter { function ->
            function.annotationEntries.any { it.shortName?.asString() == "Composable" }
        }.mapNotNull { it.name }.toSet()
        val functions = children<KtNamedFunction>(file).filter { it.name in helpers }
        if (functions.mapNotNull { it.name }.toSet() != helpers) return listOf("missing dialog helper")
        val errors = mutableListOf<String>()
        children<KtCallExpression>(host).forEach { call ->
            val name = call.calleeExpression?.text ?: return@forEach
            val inSlot = generateSequence(call.parent) { it.parent }.takeWhile { it != host }
                .filterIsInstance<org.jetbrains.kotlin.psi.KtValueArgument>()
                .any { it.getArgumentName()?.text == "extraDialogs" }
            val isComposable = name.firstOrNull()?.isUpperCase() == true || name in localComposables
            if (inSlot && isComposable && name != "DesktopSingboxDialogs") {
                errors += name
            } else if (!inSlot && (name in layoutCalls || name == "AlertDialog")) {
                errors += name
            }
        }
        functions.forEach { function ->
            children<KtCallExpression>(function).forEach callLoop@{ call ->
                val name = call.calleeExpression?.text ?: return@callLoop
                val inDialog = generateSequence(call.parent) { it.parent }.takeWhile { it != function }
                    .filterIsInstance<KtCallExpression>()
                    .any {
                        it.calleeExpression?.text in setOf(
                            "AlertDialog", "SingboxConfirmDialog", "SingboxSubscriptionEditorDialog",
                        )
                    }
                val isComposable = name.firstOrNull()?.isUpperCase() == true || name in localComposables
                val isAllowed = name == "AlertDialog" || name in allowed
                if (!inDialog && isComposable && !isAllowed) {
                    errors += name
                }
            }
        }
        return errors
    }

    fun missingRequiredRoutes(snapshot: Snapshot, routes: List<RequiredRoute>): List<String> {
        val files = parse(snapshot.kotlin)
        return routes.filterNot { route ->
            val file = files[route.path] ?: return@filterNot false
            val targetName = route.target.substringAfterLast('.')
            val targetPackage = route.target.substringBeforeLast('.')
            val targetOwners = files.filterKeys { it.startsWith(SHARED) }.filterValues { source ->
                source.packageFqName.asString() == targetPackage &&
                    source.declarations.filterIsInstance<KtNamedFunction>().any { it.name == targetName }
            }.keys
            val targetExists = targetOwners.isNotEmpty()
            val imports = file.importDirectives.mapNotNull { directive ->
                if (directive.importedFqName?.asString() == route.target) directive.aliasName ?: targetName else null
            }.toSet()
            val localNames = file.declarations.filterIsInstance<KtNamedFunction>().mapNotNull { it.name }.toSet()
            targetExists &&
                children<KtNamedFunction>(file).filter { it.name == route.host }.any { host ->
                    children<KtCallExpression>(host).any { call ->
                        val name = call.calleeExpression?.text
                        val qualified = call.parent as? KtDotQualifiedExpression
                        val target = qualified?.takeIf { it.selectorExpression == call }?.let {
                            "${it.receiverExpression.text}.$name"
                        }
                        target == route.target ||
                            (
                                target == null &&
                                    name != null &&
                                    (
                                        (name !in localNames && name in imports) ||
                                            (
                                                name == targetName &&
                                                    file.packageFqName.asString() == targetPackage &&
                                                    (name !in localNames || targetOwners.singleOrNull() == route.path)
                                                )
                                        )
                                )
                    }
                }
        }.map { "missing shared connection: ${it.path}:${it.host} -> ${it.target}" }
    }

    private fun resourceEntries(resources: Map<String, String>): Set<String> = resources.flatMap { (path, content) ->
        val properties = Properties()
        properties.load(content.reader())
        properties.stringPropertyNames().map { key -> "$path:$key=${properties.getProperty(key)}" }
    }.toSet()

    private data class Facts(
        val screens: Map<String, Int>,
        val compositors: Map<String, Int>,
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
            compositors(desktop).groupingBy { it }.eachCount(),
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
        current.compositors.forEach { (name, count) ->
            if (count > (old.compositors[name] ?: 0)) violations += "new desktop compositor: $name"
        }
        (current.textLiterals - old.literals).forEach { violations += "new desktop Text literal: $it" }
        (current.resources - old.resources).forEach { violations += "new or changed resource: $it" }
        (old.routes - current.routes).forEach { violations += "removed shared screen connection: $it" }
        return violations.sorted()
    }
}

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
            val name = entry.name
            if (!entry.isDirectory && name.endsWith(".kt")) {
                kotlin[name] = archive.readBytes().toString(Charsets.UTF_8)
            } else if (!entry.isDirectory && name.endsWith(".properties")) {
                resources[name] = archive.readBytes().toString(Charsets.UTF_8)
            }
            archive.closeEntry()
        }
        process.inputStream.transferTo(OutputStream.nullOutputStream())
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
    return Snapshot(read(ANDROID, "kt") + read(DESKTOP, "kt") + read(SHARED, "kt"), read(RESOURCES, "properties"))
}

class SharedUiArchitectureTest {
    @Test
    fun `desktop ui stays within shared screen baseline`() = withGuard { guard ->
        val violations = guard.violations(baseline(), current())
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    @Test
    fun `home status is owned by shared screen`() = withGuard { guard ->
        val violations = guard.homeStatusOwnership(current())
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    @Test
    fun `home ownership rejects detached shared cards`() = withGuard { guard ->
        val original = current()
        val path = "${SHARED}ru/ozero/app/ui/components/HomeLayout.kt"
        val source = original.kotlin.getValue(path)
        val changed = source.replace("HomeCards(cards, compact = true)", "OtherCards(cards, compact = true)")
        assertTrue(changed != source)
        assertTrue(guard.homeStatusOwnership(original.copy(kotlin = original.kotlin + (path to changed))).isNotEmpty())
    }

    @Test
    fun `home routes reject copies and disconnected IP card`() = withGuard { guard ->
        val original = current()
        assertTrue(guard.homeStatusOwnership(original).isEmpty())
        assertTrue(guard.missingRequiredRoutes(original, homeRoutes).isEmpty())
        homeRoutes.forEach { route ->
            val source = original.kotlin.getValue(route.path)
            val host = source.indexOf("fun ${route.host}(")
            assertTrue(host >= 0, route.host)
            val target = route.target.substringAfterLast('.')
            val suffix = source.substring(host)
            val call = Regex("(?<!\\p{javaJavaIdentifierPart})${Regex.escape(target)}\\(")
            val replaced = suffix.replaceFirst(call, "PlatformCopy(")
            assertTrue(replaced != suffix, route.host)
            val changed = source.substring(0, host) + replaced + "\n@Composable fun PlatformCopy() {}\n"
            val mutated = original.copy(kotlin = original.kotlin + (route.path to changed))
            assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty(), route.host)
        }
        homeRoutes.take(2).forEach { route ->
            val source = original.kotlin.getValue(route.path)
            val copy = original.copy(
                kotlin = original.kotlin + (route.path to (source + "\n@Composable fun SharedHomeScreen() {}\n")),
            )
            assertTrue(guard.homeStatusOwnership(copy).isNotEmpty(), route.host)
            assertTrue(guard.missingRequiredRoutes(copy, listOf(route)).isNotEmpty(), route.host)
        }
    }

    @Test
    fun `singbox adapter contains no platform layout`() = withGuard { guard ->
        val calls = guard.singboxAdapterLayoutCalls(current())
        assertTrue(calls.isEmpty(), calls.joinToString(", "))
        val outsideDialogs = guard.singboxHostLayoutOutsideDialogs(current())
        assertTrue(outsideDialogs.isEmpty(), outsideDialogs.joinToString(", "))
        val shared = current().kotlin.getValue("${SHARED}ru/ozero/app/ui/settings/engines/SingboxMainScreen.kt")
        assertTrue("extraContent" !in shared && "extraTopActions" !in shared)
    }

    @Test
    fun `singbox dialog helpers reject platform layout outside dialogs`() = withGuard { guard ->
        val original = current()
        val path = "${DESKTOP}ru/ozero/desktop/settings/SingboxProfileSettingsScreen.kt"
        val source = original.kotlin.getValue(path)
        listOf(
            "DesktopSingboxDialogs(dialogs, inputs, actions)",
            "DesktopSingboxProfileDialog(dialogs, inputs, actions)",
            "DesktopSingboxStatusDialog(dialogs, inputs)",
            "if (editor.showDialog) {", "editor.pendingRemoveId?.let { id ->",
        ).forEach { anchor ->
            val changed = source.replaceFirst(anchor, "Column {}\n$anchor")
            assertTrue(changed != source)
            assertTrue(
                guard.singboxHostLayoutOutsideDialogs(
                    original.copy(kotlin = original.kotlin + (path to changed)),
                ).isNotEmpty(),
            )
        }
    }

    @Test
    fun `singbox dialog slot rejects another local composable`() = withGuard { guard ->
        val original = current()
        val path = "${DESKTOP}ru/ozero/desktop/settings/SingboxProfileSettingsScreen.kt"
        val source = original.kotlin.getValue(path)
        val changed = source.replaceFirst(
            "DesktopSingboxDialogs(dialogs, inputs, actions)",
            "extraPlatformContent()\nDesktopSingboxDialogs(dialogs, inputs, actions)",
        ) + "\n@Composable fun extraPlatformContent() { Column {} }\n"
        assertTrue(changed != source)
        assertTrue(
            guard.singboxHostLayoutOutsideDialogs(
                original.copy(kotlin = original.kotlin + (path to changed)),
            ).isNotEmpty(),
        )
    }

    @Test
    fun `singbox dialog exemption rejects extra layout`() = withGuard { guard ->
        val old = Snapshot(emptyMap(), emptyMap())
        val path = "${DESKTOP}ru/ozero/desktop/settings/SingboxProfileSettingsScreen.kt"
        val changed = Snapshot(mapOf(path to "@Composable fun DesktopSingboxDialogs() { Column {} }"), emptyMap())
        assertTrue(guard.violations(old, changed).any { it.contains("new desktop compositor") })
    }

    @Test
    fun `both platforms keep their new shared ui connections`() = withGuard { guard ->
        val android = "${ANDROID}ru/ozero/app/ui/"
        val desktop = "${DESKTOP}ru/ozero/desktop/"
        val engines = "ru.ozero.app.ui.settings.engines."
        fun a(path: String, host: String, target: String) = RequiredRoute(android + path, host, target)
        fun d(path: String, host: String, target: String) = RequiredRoute(desktop + path, host, target)
        fun s(path: String, host: String, target: String) =
            RequiredRoute("${SHARED}ru/ozero/app/ui/" + path, host, target)
        val routes = listOf(
            a("servers/ServersScreen.kt", "ServersScreenContent", "ru.ozero.app.ui.servers.SharedServersScreen"),
            d("settings/DesktopServersAdapter.kt", "DesktopServers", "ru.ozero.app.ui.servers.SharedServersScreen"),
            a("settings/SettingsScreen.kt", "SettingsScreenContent", "ru.ozero.app.ui.settings.SettingsScreenRenderer"),
            d("DesktopSettingsPage.kt", "SettingsPage", "ru.ozero.app.ui.settings.SettingsScreenRenderer"),
            s(
                "settings/SettingsScreenFrame.kt", "SettingsScreenRenderer",
                "ru.ozero.app.ui.settings.SettingsScreenFrame",
            ),
            s(
                "settings/SettingsScreenFrame.kt", "SettingsScreenRenderer",
                "ru.ozero.app.ui.settings.SettingsOverviewContent",
            ),
            s("components/HomeLayout.kt", "CompactHomeLayout", "ru.ozero.app.ui.components.HomeConnectionStatus"),
            s("components/HomeLayout.kt", "RegularHomeLayout", "ru.ozero.app.ui.components.HomeConnectionStatus"),
            s("components/HomeStatus.kt", "HomeStatusCards", "ru.ozero.app.ui.components.HomeTrafficCard"),
            s("components/HomeTrafficCard.kt", "HomeTrafficCard", "ru.ozero.app.ui.components.TrafficCard"),
            d(
                "settings/DesktopLiveTrafficCard.kt", "DesktopLiveTrafficCard",
                "ru.ozero.app.ui.components.HomeTrafficCard",
            ),
            a("MainScreen.kt", "IpInfoCard", "ru.ozero.app.ui.components.HomeIpCard"),
            a("settings/engines/GfVpnSettingsScreen.kt", "GfVpnSettingsScreen", engines + "gfVpnMainScreen"),
            d("settings/DesktopGfVpnSettingsScreen.kt", "DesktopGfVpnSettingsScreen", engines + "gfVpnMainScreen"),
            a(
                "settings/engines/singbox/SingboxEngineSettingsScreen.kt",
                "SingboxEngineSettingsScreen",
                engines + "SingboxMainScreen",
            ),
            d(
                "settings/DesktopSingboxMainAdapter.kt",
                "DesktopSingboxMain",
                engines + "SingboxMainScreen",
            ),
            a(
                "settings/engines/UrnetworkEngineSettingsScreen.kt",
                "UrnetworkEngineSettingsScreen",
                engines + "UrnetworkSettingsScreen",
            ),
            d(
                "settings/UrnetworkDesktopSettingsScreen.kt",
                "UrnetworkDesktopSettingsScreen",
                engines + "UrnetworkSettingsScreen",
            ),
            s(
                "settings/engines/UrnetworkSettingsScreen.kt",
                "UrnetworkSettingsScreen",
                engines + "UrnetworkReadyContent",
            ),
            s(
                "settings/engines/UrnetworkSettingsScreen.kt",
                "UrnetworkSettingsScreen",
                engines + "UrnetworkDisconnectedContent",
            ),
            s(
                "settings/engines/UrnetworkSettingsScreen.kt",
                "UrnetworkSettingsScreen",
                engines + "UrnetworkLoadingContent",
            ),
            s("backup/BackupScreenContent.kt", "SharedBackupScreen", "ru.ozero.app.ui.backup.BackupScreenContent"),
            s("settings/LanguageScreenContent.kt", "SharedLanguageScreen", "ru.ozero.app.ui.settings.LanguageList"),
            s(
                "stats/SharedTrafficStatsScreen.kt",
                "SharedTrafficStatsScreen",
                "ru.ozero.app.ui.stats.TrafficStatsList",
            ),
            a(
                "onboarding/OnboardingScreen.kt",
                "OnboardingContentInternal",
                "ru.ozero.app.ui.onboarding.SharedOnboardingScreen",
            ),
            d(
                "DesktopOnboardingScreen.kt",
                "DesktopOnboardingScreen",
                "ru.ozero.app.ui.onboarding.SharedOnboardingScreen",
            ),
            s("onboarding/OnboardingPages.kt", "OnboardingBackup", "ru.ozero.app.ui.backup.SharedBackupScreen"),
            a("backup/BackupScreen.kt", "BackupScreen", "ru.ozero.app.ui.backup.SharedBackupScreen"),
            d("DesktopBackupScreen.kt", "DesktopBackupScreen", "ru.ozero.app.ui.backup.SharedBackupScreen"),
            a("settings/LanguageScreen.kt", "LanguageScreenContent", "ru.ozero.app.ui.settings.SharedLanguageScreen"),
            d(
                "settings/DesktopLanguageScreen.kt",
                "DesktopLanguageScreen",
                "ru.ozero.app.ui.settings.SharedLanguageScreen",
            ),
            a("logs/LogsScreen.kt", "LogsScreenContent", "ru.ozero.app.ui.logs.SharedLogsScreen"),
            d("DesktopLogsScreen.kt", "DesktopLogsScreen", "ru.ozero.app.ui.logs.SharedLogsScreen"),
            a(
                "stats/TrafficStatsScreen.kt",
                "TrafficStatsScreenContent",
                "ru.ozero.app.ui.stats.SharedTrafficStatsScreen",
            ),
            d(
                "settings/DesktopTrafficStatsScreen.kt",
                "DesktopTrafficStatsScreen",
                "ru.ozero.app.ui.stats.SharedTrafficStatsScreen",
            ),
            a(
                "settings/engines/singbox/SingboxAdvancedSettingsScreen.kt",
                "SingboxAdvancedSettingsScreen",
                engines + "SingboxAdvancedScreen",
            ),
            d(
                "settings/SingboxProfileSettingsScreen.kt",
                "SingboxProfileSettingsScreen",
                engines + "SingboxAdvancedScreen",
            ),
        )
        val violations = guard.missingRequiredRoutes(current(), routes + homeRoutes + warpRoutes() + fptnRoutes)
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    @Test
    fun `Auto adapters and priority rows reject platform substitutes`() = withGuard { guard ->
        val target = "ru.ozero.app.ui.settings.SharedAutoModeScreen"
        val routes = listOf(
            RequiredRoute(
                "${ANDROID}ru/ozero/app/ui/settings/AutoModeSettingsScreen.kt",
                "AutoModeSettingsScreen",
                target,
            ),
            RequiredRoute(
                "${DESKTOP}ru/ozero/desktop/settings/DesktopAutoModeSettingsScreen.kt",
                "DesktopAutoModeSettingsScreen",
                target,
            ),
            RequiredRoute(
                "${SHARED}ru/ozero/app/ui/settings/SharedAutoModeScreen.kt",
                "SharedAutoModeScreen",
                "ru.ozero.app.ui.settings.AutoPriorityRows",
            ),
        )
        val files = routes.map { it.path } + "${SHARED}ru/ozero/app/ui/settings/AutoPriorityRows.kt"
        val snapshot = Snapshot(current().kotlin.filterKeys { it in files }, emptyMap())
        assertTrue(guard.missingRequiredRoutes(snapshot, routes).isEmpty())
        routes.forEach { route ->
            val source = snapshot.kotlin.getValue(route.path)
            val name = route.target.substringAfterLast('.')
            val copy = source.replace("$name(", "PlatformCopy(") + "\n@Composable fun PlatformCopy() {}\n"
            val shadow = source + "\n@Composable fun $name() {}\n"
            for (changed in listOf(copy, shadow)) {
                val mutated = snapshot.copy(kotlin = snapshot.kotlin + (route.path to changed))
                assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty(), route.host)
            }
        }
    }

    @Test
    fun `settings warnings and language errors cannot be replaced by platform renderers`() = withGuard { guard ->
        val settings = "${SHARED}ru/ozero/app/ui/settings/"
        val android = "${ANDROID}ru/ozero/app/ui/settings/"
        val desktop = "${DESKTOP}ru/ozero/desktop/"
        val overview = "ru.ozero.app.ui.settings.SettingsScreenRenderer"
        val language = "ru.ozero.app.ui.settings.SharedLanguageScreen"
        val routes = listOf(
            RequiredRoute(android + "SettingsScreen.kt", "SettingsScreenContent", overview),
            RequiredRoute(desktop + "DesktopSettingsPage.kt", "SettingsPage", overview),
            RequiredRoute(android + "LanguageScreen.kt", "LanguageScreenContent", language),
            RequiredRoute(desktop + "settings/DesktopLanguageScreen.kt", "DesktopLanguageScreen", language),
            RequiredRoute(
                settings + "SettingsNetworkSecurityContent.kt", "SettingsSecurityContent",
                "ru.ozero.app.ui.settings.AlwaysOnVpnBanner",
            ),
            RequiredRoute(settings + "LanguageList.kt", "LanguageList", "ru.ozero.app.ui.settings.SettingsError"),
            RequiredRoute(settings + "LanguageList.kt", "LanguageList", "ru.ozero.app.ui.settings.LanguageRow"),
        )
        val sources = current().kotlin.filterKeys { path ->
            routes.any { it.path == path } || (path.startsWith(settings) && '/' !in path.removePrefix(settings))
        }
        val snapshot = Snapshot(sources, emptyMap())
        val missing = guard.missingRequiredRoutes(snapshot, routes)
        assertTrue(missing.isEmpty(), missing.toString())
        routes.forEach { route ->
            val name = route.target.substringAfterLast('.')
            val source = snapshot.kotlin.getValue(route.path)
            val changed = source.replaceFirst("$name(", "PlatformCopy(")
            val substituted = snapshot.copy(kotlin = snapshot.kotlin + (route.path to changed))
            assertTrue(guard.missingRequiredRoutes(substituted, listOf(route)).isNotEmpty(), route.host)
        }
    }
}

class SharedUiScreenRouteTest {
    @Test
    fun `warp transports reject local screen replacements and detached profile bodies`() = withGuard { guard ->
        val engines = "ru.ozero.app.ui.settings.engines."
        val shared = "${SHARED}ru/ozero/app/ui/settings/engines/"
        val routes = listOf(
            RequiredRoute(
                "${ANDROID}ru/ozero/app/ui/settings/engines/WarpMasqueSettingsScreen.kt",
                "WarpMasqueSettingsScreen", engines + "WarpMasqueSettingsContent",
            ),
            RequiredRoute(
                "${DESKTOP}ru/ozero/desktop/DesktopWarpTransportSettings.kt",
                "AppSettingsWarpTransports", engines + "WarpMasqueSettingsContent",
            ),
            RequiredRoute(
                shared + "WarpMasqueSettingsContent.kt",
                "WarpMasqueSettingsContent",
                engines + "WarpProfileScreen",
            ),
            RequiredRoute(
                shared + "WarpMasqueSettingsContent.kt",
                "WarpMasqueSettingsContent",
                engines + "MasqueScreenContent",
            ),
            RequiredRoute(shared + "WarpProfileScreen.kt", "WarpProfileScreen", engines + "WarpTransportHeader"),
            RequiredRoute(shared + "MasqueScreenContent.kt", "MasqueScreenContent", engines + "WarpTransportHeader"),
            RequiredRoute(
                shared + "WarpMasqueSettingsContent.kt",
                "WarpTransportHeader",
                engines + "WarpMasqueTransportSelector",
            ),
            RequiredRoute(
                shared + "WarpMasqueTransportSelector.kt",
                "WarpMasqueTransportSelector",
                engines + "ByeDpiModeSelector",
            ),
        )
        val paths = routes.map { it.path } + listOf(
            shared + "ByeDpiModeSelector.kt",
            "${ANDROID}ru/ozero/app/ui/settings/engines/WarpEngineSettingsScreen.kt",
            "${ANDROID}ru/ozero/app/ui/settings/engines/MasqueSettingsScreen.kt",
            "${DESKTOP}ru/ozero/desktop/settings/WarpProfileSettingsScreen.kt",
            "${DESKTOP}ru/ozero/desktop/settings/DesktopMasqueSettingsScreen.kt",
        )
        val original = Snapshot(current().kotlin.filterKeys { it in paths }, emptyMap())
        assertTrue(guard.missingRequiredRoutes(original, routes).isEmpty())
        assertTrue(guard.warpOwnership(original).isEmpty())
        listOf(
            shared + "WarpMasqueSettingsContent.kt" to
                ("warp: WarpProfileState" to "warp: @Composable () -> Unit"),
            shared + "WarpMasqueTransportSelector.kt" to
                ("ByeDpiModeSelector(" to "SingleChoiceSegmentedButtonRow {}; ByeDpiModeSelector("),
            routes.first().path to ("WarpMasqueSettingsContent(" to "Column {}; WarpMasqueSettingsContent("),
            routes[1].path to ("WarpMasqueSettingsContent(" to "Text(error); WarpMasqueSettingsContent("),
        ).forEach { (path, mutation) ->
            val source = original.kotlin.getValue(path).replace(mutation.first, mutation.second)
            val mutant = original.copy(kotlin = original.kotlin + (path to source))
            assertTrue(guard.warpOwnership(mutant).isNotEmpty(), path)
        }
        routes.forEach { route ->
            val source = original.kotlin.getValue(route.path)
            val target = route.target.substringAfterLast('.')
            val copy = source.replace("$target(", "LocalRenderer(") + "\n@Composable fun LocalRenderer() {}"
            val mutated = original.copy(kotlin = original.kotlin + (route.path to copy))
            assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty())
            if (!route.path.startsWith(SHARED)) {
                val shadow = source + "\n@Composable fun $target() {}"
                val local = original.copy(kotlin = original.kotlin + (route.path to shadow))
                assertTrue(guard.missingRequiredRoutes(local, listOf(route)).isNotEmpty())
            }
        }
    }

    @Test
    fun `servers adapters reject a platform screen substituted for the shared screen`() = withGuard { guard ->
        val snapshot = current()
        val routes = listOf(
            RequiredRoute(
                "${ANDROID}ru/ozero/app/ui/servers/ServersScreen.kt",
                "ServersScreenContent", "ru.ozero.app.ui.servers.SharedServersScreen",
            ),
            RequiredRoute(
                "${DESKTOP}ru/ozero/desktop/settings/DesktopServersAdapter.kt",
                "DesktopServers", "ru.ozero.app.ui.servers.SharedServersScreen",
            ),
        )
        assertTrue(guard.missingRequiredRoutes(snapshot, routes).isEmpty())
        routes.forEach { route ->
            val source = snapshot.kotlin.getValue(route.path)
            val substituted = source.replace("SharedServersScreen(", "PlatformServersScreen(") +
                "\nfun PlatformServersScreen() {}\n"
            assertTrue(source != substituted)
            assertTrue(
                guard.missingRequiredRoutes(
                    snapshot.copy(kotlin = snapshot.kotlin + (route.path to substituted)), listOf(route),
                ).isNotEmpty(),
            )
        }
    }

    @Test
    fun `logs adapters reject a platform screen substituted for the shared screen`() = withGuard { guard ->
        val snapshot = current()
        val routes = listOf(
            RequiredRoute(
                "${ANDROID}ru/ozero/app/ui/logs/LogsScreen.kt",
                "LogsScreenContent", "ru.ozero.app.ui.logs.SharedLogsScreen",
            ),
            RequiredRoute(
                "${DESKTOP}ru/ozero/desktop/DesktopLogsScreen.kt",
                "DesktopLogsScreen", "ru.ozero.app.ui.logs.SharedLogsScreen",
            ),
        )
        assertTrue(guard.missingRequiredRoutes(snapshot, routes).isEmpty())
        routes.forEach { route ->
            val source = snapshot.kotlin.getValue(route.path)
            val replaced = source.replace("SharedLogsScreen(", "PlatformLogsScreen(")
            assertTrue(source != replaced)
            val substituted = replaced + "\nfun PlatformLogsScreen() {}\n"
            val mutated = snapshot.copy(kotlin = snapshot.kotlin + (route.path to substituted))
            assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty())
        }
    }

    @Test
    fun `backup cannot bypass the shared screen or substitute its action layout`() = withGuard { guard ->
        val original = current()
        val screen = "ru.ozero.app.ui.backup.SharedBackupScreen"
        val routes = listOf(
            RequiredRoute("${ANDROID}ru/ozero/app/ui/backup/BackupScreen.kt", "BackupScreen", screen),
            RequiredRoute("${DESKTOP}ru/ozero/desktop/DesktopBackupScreen.kt", "DesktopBackupScreen", screen),
            RequiredRoute(
                "${SHARED}ru/ozero/app/ui/backup/BackupScreenContent.kt",
                "SharedBackupScreen", "ru.ozero.app.ui.backup.BackupScreenContent",
            ),
        )
        assertTrue(guard.missingRequiredRoutes(original, routes).isEmpty())
        routes.forEach { route ->
            val source = original.kotlin.getValue(route.path)
            val target = route.target.substringAfterLast('.')
            val local = source.replace("$target(", "LocalBackup(") + "\nfun LocalBackup() {}\n"
            val mutated = original.copy(kotlin = original.kotlin + (route.path to local))
            assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty())
        }
    }

    @Test
    fun `stats adapters reject a platform screen substituted for the shared screen`() = withGuard { guard ->
        val snapshot = current()
        val routes = listOf(
            RequiredRoute(
                "${ANDROID}ru/ozero/app/ui/stats/TrafficStatsScreen.kt",
                "TrafficStatsScreenContent", "ru.ozero.app.ui.stats.SharedTrafficStatsScreen",
            ),
            RequiredRoute(
                "${DESKTOP}ru/ozero/desktop/settings/DesktopTrafficStatsScreen.kt",
                "DesktopTrafficStatsScreen", "ru.ozero.app.ui.stats.SharedTrafficStatsScreen",
            ),
        )
        assertTrue(guard.missingRequiredRoutes(snapshot, routes).isEmpty())
        routes.forEach { route ->
            val source = snapshot.kotlin.getValue(route.path)
            val replaced = source.replace("SharedTrafficStatsScreen(", "PlatformTrafficStatsScreen(")
            assertTrue(source != replaced)
            val substituted = replaced + "\nfun PlatformTrafficStatsScreen() {}\n"
            val mutated = snapshot.copy(kotlin = snapshot.kotlin + (route.path to substituted))
            assertTrue(guard.missingRequiredRoutes(mutated, listOf(route)).isNotEmpty())
        }
    }

    @Test
    fun `fptn routes reject missing and substituted calls on both platforms and in shared screen`() =
        withGuard { guard ->
            val original = current()
            assertTrue(guard.missingRequiredRoutes(original, fptnRoutes).isEmpty())
            fptnRoutes.forEach { route ->
                val source = original.kotlin.getValue(route.path)
                val target = route.target.substringAfterLast('.')
                val substitute = when (target) {
                    "FptnSharedScreen" -> "FptnSettingsContent"
                    "FptnTokenCard" -> "LocalTokenCard"
                    else -> "FptnTokenCard"
                }
                listOf("MissingFptnCall", substitute).forEach { replacement ->
                    val changed = source.replace("$target(", "$replacement(")
                    assertTrue(changed != source)
                    val mutated = original.copy(kotlin = original.kotlin + (route.path to changed))
                    assertTrue(guard.missingRequiredRoutes(mutated, fptnRoutes).isNotEmpty())
                }
            }
            fptnRoutes.take(2).forEach { route ->
                val source = original.kotlin.getValue(route.path)
                val substitute = source + "\nfun FptnSharedScreen() {}\n"
                val mutated = original.copy(kotlin = original.kotlin + (route.path to substitute))
                assertTrue(guard.missingRequiredRoutes(mutated, fptnRoutes).isNotEmpty())
            }
        }
}

class SharedUiGuardMutationTest {
    @Test
    fun `required connection rejects missing wrong host and wrong import`() = withGuard { guard ->
        val route = RequiredRoute("${DESKTOP}Host.kt", "Host", "shared.Content")
        val shared = "${SHARED}Content.kt"
        val valid = Snapshot(
            mapOf(
                shared to "package shared\nfun Content() {}",
                route.path to "import shared.Content\nfun Host() { Content() }",
            ),
            emptyMap(),
        )
        assertTrue(guard.missingRequiredRoutes(valid, listOf(route)).isEmpty())
        listOf(
            "import shared.Content\nfun Other() { Content() }\nfun Host() {}",
            "import elsewhere.Content\nfun Host() { Content() }",
            "import shared.Content\nfun Host() {}",
        ).forEach { changed ->
            val detached = valid.copy(kotlin = valid.kotlin + (route.path to changed))
            assertTrue(guard.missingRequiredRoutes(detached, listOf(route)).isNotEmpty())
        }
        val qualified = valid.copy(kotlin = valid.kotlin + (route.path to "fun Host() { shared.Content() }"))
        assertTrue(guard.missingRequiredRoutes(qualified, listOf(route)).isEmpty())
        assertTrue(guard.missingRequiredRoutes(valid.copy(kotlin = valid.kotlin - shared), listOf(route)).isNotEmpty())
    }

    @Test
    fun `shared route resolves same file without accepting a platform substitute`() = withGuard { guard ->
        val path = "${SHARED}Settings.kt"
        val route = RequiredRoute(path, "Renderer", "shared.Frame")
        val valid = Snapshot(mapOf(path to "package shared\nfun Frame() {}\nfun Renderer() { Frame() }"), emptyMap())
        assertTrue(guard.missingRequiredRoutes(valid, listOf(route)).isEmpty())
        val duplicate = valid.copy(kotlin = valid.kotlin + ("${SHARED}Other.kt" to "package shared\nfun Frame() {}"))
        assertTrue(guard.missingRequiredRoutes(duplicate, listOf(route)).isNotEmpty())
        val platformPath = "${DESKTOP}Settings.kt"
        val platformRoute = RequiredRoute(platformPath, "Renderer", "shared.Frame")
        val substitute = valid.copy(
            kotlin = valid.kotlin + (
                platformPath to "import shared.Frame\nfun Frame() {}\nfun Renderer() { Frame() }"
                ),
        )
        assertTrue(guard.missingRequiredRoutes(substitute, listOf(platformRoute)).isNotEmpty())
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
    fun `standalone desktop compositor without Screen suffix is rejected`() = withGuard { guard ->
        val old = Snapshot(emptyMap(), emptyMap())
        val changed = Snapshot(mapOf("${DESKTOP}New.kt" to "@Composable fun Extra() { Column {} }"), emptyMap())
        assertTrue(guard.violations(old, changed).any { it.contains("new desktop compositor") })
    }

    @Test
    fun `new literal through variable and wrapper is rejected`() = withGuard { guard ->
        val path = "${DESKTOP}Existing.kt"
        val old = Snapshot(mapOf(path to "@Composable fun ExistingScreen() { Text(\"Old\") }"), emptyMap())
        val variable = Snapshot(
            mapOf(path to "@Composable fun ExistingScreen() { val label = \"New\"; Text(label) }"),
            emptyMap(),
        )
        val wrapper = Snapshot(
            mapOf(path to "@Composable fun ExistingScreen() { Text(localize(\"New\")) }"),
            emptyMap(),
        )
        assertTrue(guard.violations(old, variable).any { it.contains("new desktop Text literal") })
        assertTrue(guard.violations(old, wrapper).any { it.contains("new desktop Text literal") })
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
        val old = Snapshot(
            mapOf(
                shared to "package shared\n@Composable fun CanonicalScreen() {}",
                desktop to "import shared.CanonicalScreen\nfun Host() { CanonicalScreen() }",
            ),
            emptyMap(),
        )
        val changed = old.copy(kotlin = old.kotlin + (desktop to "fun Host() { OtherScreen() }"))
        assertTrue(guard.violations(old, changed).any { it.contains("removed shared screen connection") })
    }

    @Test
    fun `linux authorization exemption applies only to its credential surface`() = withGuard { guard ->
        val old = Snapshot(emptyMap(), emptyMap())
        val path = "${DESKTOP}ru/ozero/desktop/LinuxAuthOverlay.kt"
        val authorized = Snapshot(
            mapOf(path to "@Composable fun LinuxAuthOverlayContent() { Column {} }"), emptyMap(),
        )
        val extra = authorized.copy(kotlin = mapOf(path to "@Composable fun OtherContent() { Column {} }"))
        assertTrue(guard.violations(old, authorized).none { it.contains("new desktop compositor") })
        assertTrue(guard.violations(old, extra).any { it.contains("new desktop compositor") })
    }

    @Test
    fun `warp wrapper must actually call the canonical selector`() = withGuard { guard ->
        val desktop = "${DESKTOP}Host.kt"
        val shared = "${SHARED}Warp.kt"
        val packageName = "ru.ozero.app.ui.settings.engines"
        val old = Snapshot(
            mapOf(
                shared to "package $packageName\n@Composable fun WarpMasqueTransportSelector() {}",
                desktop to "import $packageName.WarpMasqueTransportSelector\n" +
                    "fun Host() { WarpMasqueTransportSelector() }",
            ),
            emptyMap(),
        )
        val desktopWrapper = "import $packageName.WarpMasqueSettingsContent\n" +
            "fun Host() { WarpMasqueSettingsContent() }"
        val wrapper = "package $packageName\n@Composable fun WarpMasqueTransportSelector() {}\n" +
            "@Composable fun WarpMasqueSettingsContent() { WarpMasqueTransportSelector() }"
        val valid = old.copy(kotlin = mapOf(shared to wrapper, desktop to desktopWrapper))
        val detached = valid.copy(
            kotlin = valid.kotlin + (shared to wrapper.replace("{ WarpMasqueTransportSelector() }", "{}")),
        )
        assertTrue(guard.violations(old, valid).none { it.contains("removed shared screen connection") })
        assertTrue(guard.violations(old, detached).any { it.contains("removed shared screen connection") })
    }
}
