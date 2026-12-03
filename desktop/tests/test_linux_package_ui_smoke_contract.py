import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
MAIN = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt"
SMOKE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/DesktopByeDpiPackageUiSmoke.kt"
BUILD = ROOT / "desktop/build.gradle.kts"
WORKFLOW = ROOT / ".github/workflows/desktop.yml"


class LinuxPackageUiSmokeContractTest(unittest.TestCase):
    def test_installed_bye_dpi_ui_smoke_renders_production_screen_and_checks_live_window(self):
        main = MAIN.read_text(encoding="utf-8")
        smoke = SMOKE.read_text(encoding="utf-8")
        build = BUILD.read_text(encoding="utf-8")
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertIn('mainClass = "ru.ozero.desktop.MainKt"', build)
        self.assertIn('fun main(args: Array<String>)', main)
        self.assertIn('args.contentEquals(arrayOf("--linux-bye-dpi-ui-smoke"))', main)
        self.assertIn("runByeDpiPackageUiSmoke()", main)
        self.assertIn("main()", main[main.index("fun main(args: Array<String>)"):])
        self.assertIn("internal fun ByeDpiDesktopSettingsScreen(", main)
        self.assertIn("ByeDpiDesktopSettingsScreen(", smoke)
        self.assertIn("OzeroDesktopTheme", smoke)
        self.assertIn("height(300.dp)", smoke)
        self.assertIn('title = "Ozero ByeDPI Nested Scroll Smoke"', smoke)
        self.assertIn("WindowExceptionHandler { failure -> throw failure }", smoke)
        self.assertIn("--linux-bye-dpi-ui-smoke", workflow)
        self.assertIn('"^Ozero ByeDPI Nested Scroll Smoke$"', workflow)
        self.assertIn('kill -0 "$app_pid"', workflow)


if __name__ == "__main__":
    unittest.main()
