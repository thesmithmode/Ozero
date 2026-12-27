"""The isolated static DNS workload must retain its coverage workspace."""

import os
from pathlib import Path
import runpy
import sys
import unittest
from unittest import mock


class StaticDnsCoverageTest(unittest.TestCase):
    def test_unshare_receives_only_the_declared_coverage_workspace(self):
        script = Path(__file__).with_name("smoke_linux_deb_static_dns_proof.py")
        main = runpy.run_path(str(script))["main"]
        env = {"OZERO_CI_INSTALLED_COVERAGE_ROOT": "/var/tmp/ozero-installed-coverage.123456",
               "UNRELATED_SECRET": "must-not-be-inherited"}
        with mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(sys, "argv", [str(script), "--owner-uid", "1000", "--launcher", "/x/Ozero"]), \
                mock.patch.object(Path, "resolve", return_value=Path("/x/Ozero")), \
                mock.patch.object(os, "geteuid", return_value=0), \
                mock.patch.object(os, "open", side_effect=[3, 4, 5]), \
                mock.patch.object(os, "close"), \
                mock.patch("subprocess.run") as run:
            main()
        child = run.call_args.kwargs["env"]
        self.assertEqual(env["OZERO_CI_INSTALLED_COVERAGE_ROOT"], child["OZERO_CI_INSTALLED_COVERAGE_ROOT"])
        self.assertNotIn("UNRELATED_SECRET", child)


if __name__ == "__main__":
    unittest.main()
