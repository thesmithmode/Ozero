import pathlib
import runpy
import unittest
from unittest import mock


ROOT = pathlib.Path(__file__).resolve().parents[2]
SMOKE = ROOT / "desktop/tests/smoke_linux_deb_byedpi.py"
WORKFLOW = ROOT / ".github/workflows/desktop.yml"
FIXTURE = runpy.run_path(str(SMOKE))
SUSTAIN = FIXTURE["sustained_requests"]
GLOBALS = SUSTAIN.__globals__


class InstalledByeDpiSmokeTest(unittest.TestCase):
    def test_six_requests_continue_after_the_disconnect_window(self):
        child = mock.Mock()
        child.poll.return_value = None
        request = mock.Mock()
        with mock.patch.dict(GLOBALS["traffic"], {"request_through_socks": request}):
            with mock.patch.object(GLOBALS["time"], "sleep") as sleep:
                with mock.patch.object(GLOBALS["time"], "monotonic", side_effect=[10.0, 13.25]):
                    SUSTAIN([child], 1234, 5678)
        self.assertEqual(6, request.call_count)
        self.assertEqual(5, sleep.call_count)
        request.assert_called_with(1234, 5678)
        self.assertEqual(7, child.poll.call_count)

    def test_exited_child_or_short_observation_fails(self):
        child = mock.Mock()
        child.poll.side_effect = [None, 1]
        with mock.patch.dict(GLOBALS["traffic"], {"request_through_socks": mock.Mock()}):
            with mock.patch.object(GLOBALS["time"], "sleep"):
                with mock.patch.object(GLOBALS["time"], "monotonic", return_value=10.0):
                    with self.assertRaisesRegex(RuntimeError, "exited"):
                        SUSTAIN([child], 1234, 5678)
        child.poll.side_effect = None
        child.poll.return_value = None
        with mock.patch.dict(GLOBALS["traffic"], {"request_through_socks": mock.Mock()}):
            with mock.patch.object(GLOBALS["time"], "sleep"):
                with mock.patch.object(GLOBALS["time"], "monotonic", side_effect=[10.0, 12.0]):
                    with self.assertRaisesRegex(RuntimeError, "observation"):
                        SUSTAIN([child], 1234, 5678)

    def test_installed_artifact_smoke_is_isolated_and_consumes_the_fresh_profile(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        step = workflow.split("      - name: Render installed ByeDPI settings in a constrained viewport", 1)[1]
        step = step.split("      - name: Stage third-party source directions", 1)[0]
        self.assertIn("sudo unshare --net", step)
        self.assertIn("ip link set lo up", step)
        self.assertIn("smoke_linux_deb_byedpi.py", step)
        self.assertIn("fresh-byedpi-runtime.json", step)
        source = SMOKE.read_text(encoding="utf-8")
        self.assertIn("/opt/ozero/lib/app", source)
        self.assertIn("sustained_requests([byedpi]", source)
        self.assertIn("sustained_requests([byedpi, singbox]", source)
        self.assertIn("assert_port_released(port)", source)


if __name__ == "__main__":
    unittest.main()
