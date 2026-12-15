import importlib.util
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest import mock


SCRIPT = Path(__file__).resolve().parent / "smoke_linux_deb_leftovers.py"
SPEC = importlib.util.spec_from_file_location("smoke_linux_deb_leftovers", SCRIPT)
leftovers = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(leftovers)


def completed(stdout="", returncode=0):
    return SimpleNamespace(stdout=stdout, returncode=returncode)


class LeftoverDetectionTest(unittest.TestCase):
    def setUp(self):
        self.helper = leftovers.load_helper_constants()
        self.state = tempfile.TemporaryDirectory()
        self.addCleanup(self.state.cleanup)
        self.helper.STATE_DIRECTORY = self.state.name

    def fake_run(self, links=(), rules=(), routes=(), nft_present=False):
        def run(arguments, **_):
            if arguments[0] == "ip":
                if "link" in arguments:
                    return completed(json.dumps(list(links)))
                if "rule" in arguments:
                    return completed(json.dumps(list(rules)))
                return completed(json.dumps(list(routes)))
            return completed(returncode=0 if nft_present else 1)
        return run

    def test_clean_system_passes(self):
        with mock.patch.object(leftovers.subprocess, "run", side_effect=self.fake_run([{"ifname": "eth0"}])), \
                mock.patch.object(leftovers.os.path, "exists", return_value=True), \
                mock.patch.object(leftovers.os.path, "lexists", return_value=False):
            self.assertEqual([], leftovers.find_leftovers(self.helper, removed=True))

    def test_every_kind_of_leftover_is_reported(self):
        Path(self.state.name, "11111111-2222-4333-8444-555555555555.json").write_text("{}")
        run = self.fake_run(
            links=[{"ifname": "ozero-sbox"}],
            rules=[{"priority": self.helper.TUNNEL_PRIORITY, "table": "main"}],
            routes=[{"dst": "default"}],
            nft_present=True,
        )
        with mock.patch.object(leftovers.subprocess, "run", side_effect=run), \
                mock.patch.object(leftovers.os.path, "exists", return_value=True), \
                mock.patch.object(leftovers.os.path, "lexists", return_value=True):
            problems = leftovers.find_leftovers(self.helper, removed=True)
        text = "\n".join(problems)
        for expected in ("interface ozero-sbox", "policy rule", "route table", "inet ozero_dns", "lease files", "/usr/libexec/ozero"):
            self.assertIn(expected, text)

    def test_main_reports_and_fails_on_leftovers(self):
        with mock.patch.object(leftovers, "find_leftovers", return_value=["interface ozero0 remains"]):
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(1, leftovers.main(["--after-purge"]))
        self.assertIn("::error title=Ozero leftover::interface ozero0 remains", out.getvalue())
        with mock.patch.object(leftovers, "find_leftovers", return_value=[]):
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(0, leftovers.main([]))
        self.assertIn("OZERO_NO_LEFTOVERS_OK", out.getvalue())

    def test_failed_ip_queries_are_treated_as_empty(self):
        with mock.patch.object(leftovers.subprocess, "run", return_value=completed(returncode=1)):
            self.assertEqual([], leftovers.ip_json("link", "show"))


if __name__ == "__main__":
    unittest.main()
