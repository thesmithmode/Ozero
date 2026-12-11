package binaries

import org.assertj.core.api.Assertions.assertThat
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class JacocoPluginBehaviorTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `jacoco plugin configures jvm projects`() {
        val project = ProjectBuilder.builder().withProjectDir(tmp.toFile()).build()
        project.plugins.apply("org.jetbrains.kotlin.jvm")
        project.plugins.apply("ozero.jacoco")

        assertThat(project.tasks.findByName("jacocoTestReport")).isNotNull
        assertThat(project.tasks.findByName("jacocoTestCoverageVerification")).isNotNull
    }

    @Test
    fun `jacoco plugin configures android projects`() {
        val project = ProjectBuilder.builder().withProjectDir(tmp.resolve("android").toFile()).build()
        project.plugins.apply("com.android.library")
        project.plugins.apply("org.jetbrains.kotlin.android")
        project.plugins.apply("ozero.jacoco")

        val javaClass = project.layout.buildDirectory
            .dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
            .get().file("probe/JavaProbe.class").asFile
        val kotlinClass = project.layout.buildDirectory
            .dir("tmp/kotlin-classes/debug")
            .get().file("probe/KotlinProbe.class").asFile
        Files.createDirectories(javaClass.parentFile.toPath())
        Files.createDirectories(kotlinClass.parentFile.toPath())
        Files.write(javaClass.toPath(), byteArrayOf(0))
        Files.write(kotlinClass.toPath(), byteArrayOf(0))

        val expectedClasses = setOf(javaClass, kotlinClass)
        val report = project.tasks.named<JacocoReport>("jacocoTestReport").get()
        val verification = project.tasks
            .named<JacocoCoverageVerification>("jacocoTestCoverageVerification")
            .get()

        assertThat(report.classDirectories.files).containsExactlyInAnyOrderElementsOf(expectedClasses)
        assertThat(verification.classDirectories.files).containsExactlyInAnyOrderElementsOf(expectedClasses)
    }
}
