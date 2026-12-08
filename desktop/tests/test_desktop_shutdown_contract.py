import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
MAIN_FILE = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt"
SEQUENCE_TEST_FILE = ROOT / "desktop/src/test/kotlin/ru/ozero/desktop/DesktopShutdownSequenceTest.kt"


class DesktopShutdownContractTest(unittest.TestCase):
    def test_window_close_uses_bounded_background_shutdown(self):
        main = MAIN_FILE.read_text(encoding="utf-8")
        self.assertIn("onCloseRequest = ::requestShutdown", main)
        self.assertIn("shutdownExecutor.submit<Boolean>", main)
        self.assertIn("stopTask.get(DESKTOP_SHUTDOWN_BUDGET_SECONDS, TimeUnit.SECONDS)", main)
        self.assertIn("stopTask.cancel(true)", main)
        self.assertIn("private const val DESKTOP_SHUTDOWN_BUDGET_SECONDS = 60L", main)

    def test_shutdown_failure_keeps_user_informed_and_allows_retry_or_explicit_exit(self):
        main = MAIN_FILE.read_text(encoding="utf-8")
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
