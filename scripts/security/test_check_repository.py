import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from check_repository import violations


class RepositoryHygieneTest(unittest.TestCase):
    def test_local_paths(self):
        for path in (".codex/config.toml", ".codex/AGENTS.md", "docs/PRD.md", "docs/SPEC.md", ".memory/index.md", ".env", ".env.local", ".aws/config", "docs/agents/a.md", "MEMORY.md", "memory.md", "a.p12", "a.pfx"):
            self.assertIn("local or sensitive file", list(violations(path, b"")))

    def test_project_instructions(self):
        for path in ("AGENTS.md", "nested/AGENTS.md", "nested/agents.md"):
            self.assertEqual([], list(violations(path, b"Project instructions")))
            self.assertIn("GitHub token", list(violations(path, b"ghp_" + b"A" * 36)))

    def test_private_keys_and_public_keys(self):
        private = b"-----BEGIN " + b"PRIVATE KEY-----"
        public = b"-----BEGIN " + b"PUBLIC KEY-----"
        self.assertIn("private key", list(violations("key.pem", private)))
        self.assertEqual([], list(violations("key.pem", public)))

    def test_tokens(self):
        token = b"ghp_" + b"A" * 36
        self.assertIn("GitHub token", list(violations("config.txt", token)))
        self.assertEqual([], list(violations("config.txt", b"secrets.GITHUB_TOKEN")))


    def test_scans_index_instead_of_worktree(self):
        checker = Path(__file__).with_name("check_repository.py").resolve()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            file = root / "config.txt"
            file.write_bytes(b"ghp_" + b"A" * 36)
            subprocess.run(["git", "add", "config.txt"], cwd=root, check=True)
            file.write_text("clean")
            result = subprocess.run([sys.executable, str(checker)], cwd=root, capture_output=True)
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn(b"A" * 36, result.stdout)
            subprocess.run(["git", "add", "config.txt"], cwd=root, check=True)
            file.write_bytes(b"ghp_" + b"A" * 36)
            result = subprocess.run([sys.executable, str(checker)], cwd=root, capture_output=True)
            self.assertEqual(0, result.returncode)


if __name__ == "__main__":
    unittest.main()
