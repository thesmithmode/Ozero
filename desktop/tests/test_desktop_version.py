import importlib.util
import io
import os
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout, redirect_stderr
from pathlib import Path
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "package" / "desktop-version.py"
SPEC = importlib.util.spec_from_file_location("desktop_version", SCRIPT)
version = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(version)


class DesktopVersionFromRealGitTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.repo = self.temp.name
        environment = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_SYSTEM": os.devnull}
        self.git_env = environment
        self.git("init", "-q")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "user.name", "CI")
        self.git("config", "tag.gpgSign", "false")
        self.git("config", "commit.gpgSign", "false")

    def git(self, *arguments):
        subprocess.run(["git", "-C", self.repo, *arguments], check=True, env=self.git_env, capture_output=True)

    def commit(self, message):
        self.git("commit", "-q", "--allow-empty", "-m", message)

    def test_untagged_history_is_a_dev_preview_below_any_release(self):
        self.commit("one")
        self.commit("two")
        self.assertEqual(("0.1.0", "0.1.0~dev.2"), version.compute(self.repo))
        self.assertEqual(("0.1.77", "0.1.77~dev.2"), version.compute(self.repo, "77"))

    def test_android_tags_are_ignored_and_desktop_tags_drive_the_version(self):
        self.commit("one")
        self.git("tag", "v1.1.4")
        self.git("tag", "desktop-v0.2.0")
        self.assertEqual(("0.2.0", "0.2.0"), version.compute(self.repo))
        self.commit("two")
        self.commit("three")
        self.assertEqual(("0.2.1", "0.2.1~dev.2"), version.compute(self.repo, "900"))

    def test_non_release_desktop_tags_do_not_hide_the_last_release(self):
        self.commit("release")
        self.git("tag", "desktop-v1.2.3")
        for distance, tag in enumerate(("desktop-v1.2.4-rc.1", "desktop-v1.2.4.1"), start=1):
            with self.subTest(tag=tag):
                self.commit(tag)
                self.git("tag", tag)
                self.assertEqual(("1.2.4", f"1.2.4~dev.{distance}"), version.compute(self.repo, "77"))

    def test_debian_ordering_puts_dev_builds_between_releases(self):
        if subprocess.run(["which", "dpkg"], capture_output=True).returncode != 0:
            self.skipTest("dpkg is unavailable")
        for lower, higher in (("0.2.0", "0.2.1~dev.2"), ("0.2.1~dev.2", "0.2.1~dev.10"), ("0.2.1~dev.10", "0.2.1")):
            self.assertEqual(0, subprocess.run(["dpkg", "--compare-versions", lower, "lt", higher]).returncode, (lower, higher))

    def test_versions_beyond_windows_limits_are_refused(self):
        self.commit("one")
        self.git("tag", "desktop-v256.0.0")
        with self.assertRaises(ValueError):
            version.compute(self.repo)
        with self.assertRaises(ValueError):
            version.validate_windows(1, 1, 65536)

    def test_main_prints_both_versions_and_reports_errors(self):
        self.commit("one")
        out = io.StringIO()
        with mock.patch.dict(os.environ, {"GITHUB_RUN_NUMBER": "5"}), redirect_stdout(out):
            self.assertEqual(0, version.main([self.repo]))
        self.assertEqual("package=0.1.5\ndeb=0.1.5~dev.1\n", out.getvalue())
        err = io.StringIO()
        with mock.patch.dict(os.environ, {"GITHUB_RUN_NUMBER": "abc"}), redirect_stderr(err):
            self.assertEqual(1, version.main([self.repo]))
        self.assertIn("integer", err.getvalue())

    def test_missing_git_or_repository_falls_back_to_a_plain_preview(self):
        with mock.patch.object(version.subprocess, "run", side_effect=FileNotFoundError()):
            self.assertEqual(("0.1.0", "0.1.0~dev"), version.compute(self.repo))
        empty = tempfile.mkdtemp(dir=self.repo)
        os.rmdir(empty)
        self.assertEqual(("0.1.3", "0.1.3~dev"), version.compute(empty, "3"))


if __name__ == "__main__":
    unittest.main()
