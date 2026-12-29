import unittest
import re
import xml.etree.ElementTree as ET
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
MAIN_FILE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt"
CONTROLLER_FILE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/DesktopShutdownSequence.kt"
SEQUENCE_TEST_FILE = ROOT / "desktop/src/test/kotlin/ru/ozero/desktop/DesktopShutdownSequenceTest.kt"
RESOURCES = ROOT / "app/src/main/res"
QUALIFIERS = ("values", "values-en", "values-zh-rCN", "values-es", "values-ar",
              "values-fr", "values-hi", "values-pt", "values-de", "values-ja")
KEYS = ("stopping", "wait", "failed", "warning", "retry", "close")


def assert_dialog_wiring(test, source):
    # Comments cannot stand in for live calls or arguments.
    source = re.sub(r"/\*.*?\*/|//[^\n]*", "", source, flags=re.DOTALL)
    application = source.split("internal fun runDesktopApplication(", 1)[1].split(
        "private fun androidx.compose.ui.window.ApplicationScope.DesktopApplicationWindow(", 1
    )[0]
    window = source.split("private fun androidx.compose.ui.window.ApplicationScope.DesktopApplicationWindow(", 1)[1].split(
        "internal fun DesktopShutdownDialog(", 1
    )[0]
    dialog = source.split("internal fun DesktopShutdownDialog(", 1)[1].split(
        "internal enum class DesktopShutdownUiState", 1
    )[0]
    test.assertRegex(application, r"DesktopShutdownController\(\s*state\s*=\s*shutdownState\s*,")
    test.assertRegex(application, r"DesktopApplicationWindow\(\s*windowIcon\s*,\s*shutdown\s*,\s*shutdownState\.value\s*,")
    test.assertRegex(window, r"shutdownState\s*:\s*DesktopShutdownUiState")
    test.assertRegex(window, r"DesktopShutdownDialog\(\s*shutdownState\s*,\s*shutdown::requestShutdown\s*,\s*shutdown::leaveWithLeaseWarning\s*,?\s*\)")
    test.assertRegex(dialog, r"when\s*\(shutdownState\)")
    stopping = dialog.split("DesktopShutdownUiState.STOPPING ->", 1)[1].split("DesktopShutdownUiState.FAILED ->", 1)[0]
    failed = dialog.split("DesktopShutdownUiState.FAILED ->", 1)[1]
    for key in ("stopping", "wait"):
        test.assertIn(f'Text(desktopString("dialog_shutdown_{key}"))', stopping)
    for key in ("failed", "warning"):
        test.assertIn(f'Text(desktopString("dialog_shutdown_{key}"))', failed)
    test.assertRegex(failed, r'(?<!\w)Button\(onClick\s*=\s*onRetry\)\s*\{\s*Text\(desktopString\("dialog_shutdown_retry"\)\)')
    test.assertRegex(failed, r'TextButton\(onClick\s*=\s*onLeave\)\s*\{\s*Text\(desktopString\("dialog_shutdown_close"\)\)')


class DesktopShutdownContractTest(unittest.TestCase):
    def test_window_close_uses_bounded_background_shutdown(self):
        main = MAIN_FILE.read_text(encoding="utf-8")
        controller = CONTROLLER_FILE.read_text(encoding="utf-8")
        self.assertIn("DesktopShutdownController(", main)
        self.assertIn("onCloseRequest = shutdown::requestShutdown", main)
        self.assertIn("executor = shutdownExecutor", main)
        self.assertIn("DesktopShutdownSequence(", main)
        self.assertIn("executor.submit<Boolean> { stop() }", controller)
        self.assertIn("stopTask.get(DESKTOP_SHUTDOWN_BUDGET_SECONDS, TimeUnit.SECONDS)", controller)
        self.assertIn("stopTask.cancel(true)", controller)
        self.assertIn("private const val DESKTOP_SHUTDOWN_BUDGET_SECONDS = 60L", controller)

    def test_shutdown_failure_keeps_user_informed_and_allows_retry_or_explicit_exit(self):
        main = MAIN_FILE.read_text(encoding="utf-8")
        controller = CONTROLLER_FILE.read_text(encoding="utf-8")
        self.assertIn("state.value = DesktopShutdownUiState.FAILED", controller)
        assert_dialog_wiring(self, main)
        self.assertIn("executor.shutdownNow()", controller)

    def test_shutdown_dialog_resources_exist_in_every_supported_language(self):
        for qualifier in QUALIFIERS:
            with self.subTest(qualifier=qualifier):
                root = ET.parse(RESOURCES / qualifier / "strings_desktop_dialogs.xml").getroot()
                for key in KEYS:
                    matches = root.findall(f"string[@name='dialog_shutdown_{key}']")
                    self.assertEqual(1, len(matches), (qualifier, key))
                    self.assertTrue("".join(matches[0].itertext()).strip(), (qualifier, key))
        russian = ET.parse(RESOURCES / "values/strings_desktop_dialogs.xml").getroot()
        for key, expected in {
            "stopping": "Останавливаю подключения",
            "retry": "Повторить остановку",
            "close": "Закрыть приложение",
        }.items():
            self.assertEqual(expected, russian.find(f"string[@name='dialog_shutdown_{key}']").text)
        self.assertIn("защитный сетевой lease", russian.find("string[@name='dialog_shutdown_warning']").text)

    def test_wiring_rejects_disconnected_or_comment_only_calls(self):
        main = MAIN_FILE.read_text(encoding="utf-8")
        variants = (
            ("windowIcon, shutdown, shutdownState.value,", "windowIcon, shutdown, DesktopShutdownUiState.IDLE,"),
            ("DesktopShutdownDialog(shutdownState, shutdown::requestShutdown, shutdown::leaveWithLeaseWarning)",
             "// DesktopShutdownDialog(shutdownState, shutdown::requestShutdown, shutdown::leaveWithLeaseWarning)"),
            ("shutdown::leaveWithLeaseWarning)", "shutdown::requestShutdown)"),
            ("shutdown::requestShutdown, shutdown::leaveWithLeaseWarning)",
             "shutdown::leaveWithLeaseWarning, shutdown::leaveWithLeaseWarning)"),
            ('Text(desktopString("dialog_shutdown_warning"))', 'Text(desktopString("dialog_shutdown_failed"))'),
            ("Button(onClick = onRetry)", "Button(onClick = onLeave)"),
            ("TextButton(onClick = onLeave)", "TextButton(onClick = onRetry)"),
        )
        for original, replacement in variants:
            with self.subTest(original=original):
                self.assertIn(original, main)
                with self.assertRaises((AssertionError, IndexError)):
                    assert_dialog_wiring(self, main.replace(original, replacement, 1))

    def test_interrupted_shutdown_runs_later_cleanup_before_restoring_flag(self):
        sequence_test = SEQUENCE_TEST_FILE.read_text(encoding="utf-8")
        self.assertIn(
            "fun `interrupted stop restores the interrupt flag after all cleanup steps`()",
            sequence_test,
        )
        self.assertIn('assertEquals(listOf("policy", "second", "history:false"), events)', sequence_test)
        self.assertIn("assertTrue(Thread.currentThread().isInterrupted)", sequence_test)


if __name__ == "__main__":
    unittest.main()
