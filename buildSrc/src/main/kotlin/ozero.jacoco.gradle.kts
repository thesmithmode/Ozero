import java.math.BigDecimal
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

plugins {
    jacoco
}

jacoco {
    toolVersion = "0.8.12"
}

val isAndroid = plugins.hasPlugin("com.android.application") || plugins.hasPlugin("com.android.library")

data class CoverageThresholds(val line: BigDecimal, val branch: BigDecimal)

fun coverageThresholdsFor(projectPath: String): CoverageThresholds = when (projectPath) {
    ":app" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":common-vpn" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-urnetwork" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-byedpi" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-fptn" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-warp" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":common-net" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-masterdns" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":engine-singbox" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":singbox-subscription" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":shared-warp-settings" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":singbox-fmt" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    ":singbox-config" -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
    else -> CoverageThresholds(BigDecimal("0.95"), BigDecimal("0.95"))
}

val excludedClasses = listOf(
    "**/R.class",
    "**/R\$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/*_Hilt*.*",
    "**/*Hilt_*.*",
    "**/*_Factory.*",
    "**/*_GeneratedInjector.*",
    "**/dagger/hilt/internal/**",
    "**/hilt_aggregated_deps/**",
    "**/*\$DefaultImpls*.*",
)

if (isAndroid) {
    val compiledRoots = listOf(
        layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes"),
        layout.buildDirectory.dir("tmp/kotlin-classes/debug"),
    )
    val transformedRoot = layout.buildDirectory.dir("intermediates/classes/debug/transformDebugClassesWithAsm/dirs")
    // Hilt rewrites entry points before unit tests. Only substitute files from the original production set.
    val compiledClasses = files(compiledRoots).asFileTree.matching {
        exclude { !it.isDirectory && transformedRoot.get().file(it.path).asFile.isFile }
    }
    val transformedClasses = files(transformedRoot).asFileTree.matching {
        exclude { entry -> !entry.isDirectory && compiledRoots.none { it.get().file(entry.path).asFile.isFile } }
    }
    val androidMainClassDirectories = files(compiledClasses, transformedClasses).asFileTree.matching {
        exclude(excludedClasses)
    }

    val androidProjectPath = project.path

    fun requireAndroidMainClasses() {
        val classFiles = androidMainClassDirectories.matching { include("**/*.class") }.files
        check(classFiles.isNotEmpty()) {
            "JaCoCo found no debug main class files in ${androidMainClassDirectories.files}; " +
                "refusing to report or verify empty coverage for $androidProjectPath"
        }
    }

    tasks.withType<Test>().configureEach {
        extensions.configure<JacocoTaskExtension> {
            isIncludeNoLocationClasses = true
            excludes = listOf("jdk.internal.*")
        }
    }

    val thresholds = coverageThresholdsFor(androidProjectPath)
    tasks.register<JacocoReport>("jacocoTestReport") {
        group = "verification"
        description = "Generate JaCoCo code coverage report"

        dependsOn("testDebugUnitTest")

        sourceDirectories.setFrom(
            layout.projectDirectory.files("src/main/java", "src/main/kotlin")
        )
        classDirectories.setFrom(androidMainClassDirectories)
        executionData.setFrom(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))

        doFirst { requireAndroidMainClasses() }

        reports {
            html.required.set(true)
            xml.required.set(true)
            csv.required.set(false)
        }
    }

    tasks.register<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        group = "verification"
        description = "Verify JaCoCo code coverage meets 95% gate (line + branch)"
        dependsOn("jacocoTestReport")

        sourceDirectories.setFrom(
            layout.projectDirectory.files("src/main/java", "src/main/kotlin")
        )
        classDirectories.setFrom(androidMainClassDirectories)
        executionData.setFrom(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))

        doFirst { requireAndroidMainClasses() }

        violationRules {
            rule {
                element = "BUNDLE"
                limit {
                    counter = "LINE"
                    value = "COVEREDRATIO"
                    minimum = thresholds.line
                }
            }
            rule {
                element = "BUNDLE"
                limit {
                    counter = "BRANCH"
                    value = "COVEREDRATIO"
                    minimum = thresholds.branch
                }
            }
        }
    }
} else {
    val thresholds = coverageThresholdsFor(project.path)
    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn("test")

        sourceDirectories.setFrom(
            layout.projectDirectory.files("src/main/java", "src/main/kotlin")
        )
        classDirectories.setFrom(
            files(
                layout.buildDirectory.dir("classes/kotlin/main"),
                layout.buildDirectory.dir("classes/java/main"),
            )
                .asFileTree.matching { exclude(excludedClasses) }
        )
        executionData.setFrom(
            fileTree(layout.buildDirectory) {
                include("jacoco/test.exec", "jacoco/test*.exec", "outputs/unit_test_code_coverage/**/*.exec")
            }
        )

        reports {
            html.required.set(true)
            xml.required.set(true)
            csv.required.set(false)
        }
    }

    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn("jacocoTestReport")

        sourceDirectories.setFrom(
            layout.projectDirectory.files("src/main/java", "src/main/kotlin")
        )
        classDirectories.setFrom(
            files(
                layout.buildDirectory.dir("classes/kotlin/main"),
                layout.buildDirectory.dir("classes/java/main"),
            )
                .asFileTree.matching { exclude(excludedClasses) }
        )
        executionData.setFrom(
            fileTree(layout.buildDirectory) {
                include("jacoco/test.exec", "jacoco/test*.exec", "outputs/unit_test_code_coverage/**/*.exec")
            }
        )

        violationRules {
            rule {
                element = "BUNDLE"
                limit {
                    counter = "LINE"
                    value = "COVEREDRATIO"
                    minimum = thresholds.line
                }
            }
            rule {
                element = "BUNDLE"
                limit {
                    counter = "BRANCH"
                    value = "COVEREDRATIO"
                    minimum = thresholds.branch
                }
            }
        }
    }
}

if (isAndroid) {
    val android = extensions.findByName("android") as? com.android.build.gradle.BaseExtension
    android?.apply {
        testOptions.unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}
