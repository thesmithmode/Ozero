import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
MAIN_FILE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt"
CONTROLLER_FILE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/DesktopShutdownSequence.kt"
SEQUENCE_TEST_FILE = ROOT / "desktop/src/test/kotlin/ru/ozero/desktop/DesktopShutdownSequenceTest.kt"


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
        self.assertRegex(
            main,
            r"DesktopShutdownDialog\(\s*shutdownState\.value\s*,\s*"
            r"shutdown::requestShutdown\s*,\s*shutdown::leaveWithLeaseWarning\s*,?\s*\)",
        )
        self.assertIn("executor.shutdownNow()", controller)
        self.assertIn('Text("Останавливаю подключения")', main)
        self.assertIn('Text("Повторить остановку")', main)
        self.assertIn('Text("Закрыть приложение")', main)
        self.assertIn("защитный сетевой lease", main)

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
