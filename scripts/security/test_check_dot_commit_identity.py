import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from check_dot_commit_identity import check_identity


SCRIPT = Path(__file__).with_name("check_dot_commit_identity.py").resolve()
GOOD_NAME = "fixture-user"
GOOD_EMAIL = "123+fixture-user@users.noreply.github.com"
LEGACY_EMAIL = "fixture-user@users.noreply.github.com"
BAD_NAME = "Example Person"
BAD_EMAIL = "personal@example.test"


class DotIdentityHygieneTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "source"
        self.repo.mkdir()
        self.env = {
            **os.environ,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_CONFIG_GLOBAL": os.devnull,
            "HOME": str(self.root),
            "GIT_AUTHOR_NAME": GOOD_NAME,
            "GIT_AUTHOR_EMAIL": GOOD_EMAIL,
            "GIT_COMMITTER_NAME": GOOD_NAME,
            "GIT_COMMITTER_EMAIL": GOOD_EMAIL,
        }
        self.git("init", "--quiet", "--initial-branch=dot")
        self.before = self.commit(author=(BAD_NAME, BAD_EMAIL), committer=(BAD_NAME, BAD_EMAIL))

    def git(self, *args, repo=None, env=None):
        result = subprocess.run(
            ["git", *args],
            cwd=repo or self.repo,
            env=env or self.env,
            check=True,
            capture_output=True,
            text=True,
            timeout=20,
        )
        return result.stdout.strip()

    def commit(self, author=(GOOD_NAME, GOOD_EMAIL), committer=(GOOD_NAME, GOOD_EMAIL), message="synthetic fixture"):
        env = {
            **self.env,
            "GIT_AUTHOR_NAME": author[0],
            "GIT_AUTHOR_EMAIL": author[1],
            "GIT_COMMITTER_NAME": committer[0],
            "GIT_COMMITTER_EMAIL": committer[1],
        }
        self.git("commit", "--quiet", "--allow-empty", "--message", message, env=env)
        return self.git("rev-parse", "HEAD")

    def clone_shallow(self):
        checkout = self.root / "checkout"
        self.git("clone", "--quiet", "--depth=1", "--no-tags", self.repo.as_uri(), str(checkout), repo=self.root)
        return checkout

    def event(self, after, ids, **overrides):
        return {
            "ref": "refs/heads/dot",
            "before": self.before,
            "after": after,
            "created": False,
            "deleted": False,
            "forced": False,
            # Raw Git metadata, not the payload's asserted identities, is authoritative.
            "commits": [
                {
                    "id": oid,
                    "author": {"name": GOOD_NAME, "email": GOOD_EMAIL},
                    "committer": {"name": GOOD_NAME, "email": GOOD_EMAIL},
                }
                for oid in ids
            ],
            "head_commit": {"id": after},
            **overrides,
        }

    def run_push(self, event, repo=None, event_sha=None, raw=None):
        path = self.root / "event.json"
        path.write_text(json.dumps(event) if raw is None else raw, encoding="utf-8")
        env = {
            **self.env,
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/dot",
            "GITHUB_EVENT_PATH": str(path),
            "GITHUB_SHA": event_sha if event_sha is not None else event["after"],
        }
        return self.run_script(repo, env)

    def run_script(self, repo=None, env=None, args=()):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            cwd=repo or self.repo,
            env=env or self.env,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertNotIn(BAD_NAME, result.stdout + result.stderr)
        self.assertNotIn(BAD_EMAIL, result.stdout + result.stderr)
        return result

    def assert_failure(self, result, code):
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr.strip(), f"Dot commit identity check failed: {code}")

    def test_noreply_forms_require_matching_pseudonymous_name(self):
        def identity(name, email):
            return f"{name} <{email}> 1234567890 +0000".encode("utf-8")

        for name, email in (
            (GOOD_NAME, GOOD_EMAIL),
            (GOOD_NAME.upper(), LEGACY_EMAIL),
            ("fixture", "456+fixture@users.noreply.github.com"),
        ):
            with self.subTest(form=name):
                self.assertTrue(check_identity(identity(name, email)))
        for name, email in (
            (BAD_NAME, GOOD_EMAIL),
            (GOOD_NAME, BAD_EMAIL),
            ("different-login", GOOD_EMAIL),
            (GOOD_NAME, "0+fixture-user@users.noreply.github.com"),
            (GOOD_NAME, "123+fixture-user@users.noreply.github.com.example.test"),
            ("github-actions[bot]", "41898282+github-actions[bot]@users.noreply.github.com"),
        ):
            self.assertFalse(check_identity(identity(name, email)))

    def test_shallow_push_reads_every_new_commit_but_never_requires_old_metadata(self):
        first = self.commit()
        after = self.commit(author=(GOOD_NAME, LEGACY_EMAIL))
        checkout = self.clone_shallow()
        self.assertEqual(self.git("rev-list", "--count", "HEAD", repo=checkout), "1")

        result = self.run_push(self.event(after, [after, first]), checkout)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("(2 new commits)", result.stdout)
        self.assertEqual(self.git("rev-list", "--count", "HEAD", repo=checkout), "2")
        old = subprocess.run(
            ["git", "cat-file", "-e", self.before],
            cwd=checkout, env=self.env, capture_output=True, timeout=10,
        )
        self.assertNotEqual(old.returncode, 0)

    def test_clean_tip_cannot_hide_personal_author_in_middle_commit(self):
        first = self.commit(author=(BAD_NAME, BAD_EMAIL))
        after = self.commit()
        checkout = self.clone_shallow()
        self.assert_failure(
            self.run_push(self.event(after, [first, after]), checkout),
            "AUTHOR_IDENTITY_NOT_PSEUDONYMOUS",
        )

    def test_matching_author_does_not_hide_personal_committer(self):
        after = self.commit(committer=(BAD_NAME, BAD_EMAIL))
        self.assert_failure(self.run_push(self.event(after, [after])), "COMMITTER_IDENTITY_NOT_PSEUDONYMOUS")

    def test_clean_commit_metadata_cannot_hide_personal_attribution_trailers(self):
        for trailer in ("Co-authored-by", "Signed-off-by"):
            with self.subTest(trailer=trailer):
                self.git("reset", "--hard", self.before)
                after = self.commit(message=f"fixture\n\n{trailer}: {BAD_NAME} <{BAD_EMAIL}>")
                self.assert_failure(
                    self.run_push(self.event(after, [after])),
                    "ATTRIBUTION_NOT_PSEUDONYMOUS",
                )

    def test_pseudonymous_attribution_trailers_are_allowed(self):
        after = self.commit(message=(
            f"fixture\n\nCo-authored-by: {GOOD_NAME} <{LEGACY_EMAIL}>\n"
            f"Signed-off-by: {GOOD_NAME} <{GOOD_EMAIL}>"
        ))
        result = self.run_push(self.event(after, [after]))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_local_before_publication_check_reuses_exact_raw_range(self):
        first = self.commit()
        good = self.run_script(args=("--local-range", self.before, first))
        self.assertEqual(good.returncode, 0, good.stderr)
        after = self.commit(author=(BAD_NAME, BAD_EMAIL))
        self.assert_failure(
            self.run_script(args=("--local-range", self.before, after)),
            "AUTHOR_IDENTITY_NOT_PSEUDONYMOUS",
        )

    def test_truncated_duplicate_and_extra_records_cannot_hide_a_commit(self):
        first = self.commit()
        after = self.commit()
        checkout = self.clone_shallow()
        for ids in (
            [after],
            [first, after, after],
            [first, after, "f" * 40],
        ):
            with self.subTest(records=len(ids)):
                self.assert_failure(self.run_push(self.event(after, ids), checkout), "INCOMPLETE_PUSH_RANGE")

    def test_bad_event_and_wrong_head_fail_with_fixed_diagnostics(self):
        after = self.commit()
        event = self.event(after, [after])
        self.assert_failure(self.run_push(event, raw="{"), "MALFORMED_EVENT")
        self.assert_failure(self.run_push(event, raw='{"ref":1,"ref":2}'), "MALFORMED_EVENT")
        self.assert_failure(self.run_push(self.event(after, [after], before="0" * 40)), "INVALID_COMMIT_ID")
        self.assert_failure(self.run_push(self.event(after, [after], commits=None)), "INCOMPLETE_PUSH_RANGE")
        self.assert_failure(self.run_push(self.event(after, [after], head_commit=None)), "INCOMPLETE_PUSH_RANGE")
        self.assert_failure(self.run_push(event, event_sha=self.before), "HEAD_MISMATCH")
        self.git("checkout", "--quiet", self.before)
        self.assert_failure(self.run_push(event), "HEAD_MISMATCH")

    def test_ref_creation_deletion_and_force_need_separate_review(self):
        after = self.commit()
        for flag in ("created", "deleted", "forced"):
            self.assert_failure(self.run_push(self.event(after, [after], **{flag: True})), "UNSUPPORTED_PUSH")
        self.assert_failure(self.run_push(self.event(after, [after], ref="refs/heads/main")), "NOT_DOT_PUSH")

    def test_merge_commit_is_not_silently_treated_as_a_linear_push(self):
        first = self.commit()
        before_tree = self.git("rev-parse", f"{self.before}^{{tree}}")
        side = self.git("commit-tree", before_tree, "-p", self.before, "-m", "side")
        merge = self.git("commit-tree", before_tree, "-p", first, "-p", side, "-m", "merge")
        self.git("reset", "--hard", merge)
        checkout = self.clone_shallow()
        self.assert_failure(self.run_push(self.event(merge, [first, side, merge]), checkout), "NONLINEAR_COMMIT_RANGE")


if __name__ == "__main__":
    unittest.main()
