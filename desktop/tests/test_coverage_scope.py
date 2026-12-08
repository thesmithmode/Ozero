import unittest

from desktop.scripts.coverage_scope import needs_kotlin_coverage


class DesktopCoverageScopeTest(unittest.TestCase):
    def test_desktop_production_sources_require_coverage(self):
        changes = (
            "desktop/src/main/kotlin/ru/ozero/Main.kt",
            "desktop/src/main/java/ru/ozero/NativeBridge.java",
            "shared-routing-ui/src/commonMain/kotlin/ru/ozero/Editor.kt",
            "shared-routing-ui/src/jvmMain/kotlin/ru/ozero/DesktopPlatform.kt",
            "shared-warp-settings/src/main/kotlin/ru/ozero/Settings.kt",
            "singbox-fmt/src/main/java/ru/ozero/Format.kt",
            "singbox-config/src/main/java/ru/ozero/Config.kt",
            "singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser/Parser.java",
            "engines-core/src/main/java/ru/ozero/enginescore/Engine.java",
            "desktop/build.gradle.kts",
            "detekt.yml",
            "desktop/detekt-desktop.yml",
            "desktop/detekt-baseline.xml",
            "shared-routing-ui/build.gradle.kts",
            "buildSrc/build.gradle.kts",
            "buildSrc/settings.gradle.kts",
            "buildSrc/src/main/kotlin/CoveragePlugin.kt",
            ".github/workflows/desktop.yml",
            "desktop/scripts/coverage_scope.py",
            "desktop/scripts/verify_coverage_baseline.py",
            "desktop/tests/test_coverage_scope.py",
            "gradle/wrapper/gradle-wrapper.properties",
        )

        for path in changes:
            with self.subTest(path=path):
                self.assertTrue(needs_kotlin_coverage([path]))

    def test_non_production_changes_do_not_require_coverage(self):
        changes = (
            "AGENTS.md",
            "desktop/src/test/kotlin/ru/ozero/MainTest.kt",
            "shared-routing-ui/src/jvmTest/kotlin/ru/ozero/EditorTest.kt",
            "docs/architecture.md",
            "desktop/resources/icon.svg",
        )

        for path in changes:
            with self.subTest(path=path):
                self.assertFalse(needs_kotlin_coverage([path]))

    def test_empty_or_mixed_changes_follow_production_presence(self):
        self.assertFalse(needs_kotlin_coverage([]))
        self.assertTrue(
            needs_kotlin_coverage(
                ["AGENTS.md", "desktop/src/main/kotlin/ru/ozero/Main.kt"]
            )
        )


if __name__ == "__main__":
    unittest.main()
