import importlib.machinery
import importlib.util
from pathlib import Path
import runpy
import unittest


ROOT = Path(__file__).resolve().parents[1]
loader = importlib.machinery.SourceFileLoader("warp_helper", str(ROOT / "linux/ozero-net-helper"))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
smoke = runpy.run_path(str(ROOT / "tests/smoke_linux_deb_warp.py"))


class WarpSmokeTimeoutTest(unittest.TestCase):
    def test_broker_handshake_timeout_is_accepted(self):
        failure = helper.HelperError("The WARP peer did not complete a handshake")
        broker = helper.SessionBroker
        code, params = broker._safe_error_payload(broker._safe_failure_message(failure), failure)
        self.assertEqual((code, params), ("WARP_HANDSHAKE_TIMEOUT", {}))
        smoke["require_handshake_timeout"]({"ok": False, "error_code": code}, 46, 45)

    def test_rejects_other_failures_success_and_early_timeout(self):
        check = smoke["require_handshake_timeout"]
        for response, elapsed in (({"ok": False, "error_code": "HELPER_FAILED"}, 46),
                                  ({"ok": True, "error_code": "WARP_HANDSHAKE_TIMEOUT"}, 46),
                                  ({"ok": False, "error_code": "WARP_HANDSHAKE_TIMEOUT"}, 44)):
            with self.subTest(response=response, elapsed=elapsed), self.assertRaises(RuntimeError):
                check(response, elapsed, 45)
