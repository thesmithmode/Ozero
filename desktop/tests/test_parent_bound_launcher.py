import importlib.machinery
import importlib.util
import os
from pathlib import Path
import shutil
import socket
import stat
import subprocess
import tempfile
import threading
import time
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_parent_bound", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class ParentBoundLauncherTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("setpriv"), "setpriv is required")
    def test_runtime_survives_the_session_start_thread_that_requested_it(self):
        launcher = helper.ParentBoundProcessLauncher()
        started = {}

        def start_worker():
            started["process"] = launcher.launch(
                [shutil.which("setpriv"), "--pdeathsig=TERM", "--", "sleep", "30"],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            time.sleep(0.3)

        worker = threading.Thread(target=start_worker)
        worker.start()
        worker.join()
        process = started["process"]
        try:
            time.sleep(0.7)
            self.assertIsNone(process.poll())
        finally:
            process.kill()
            process.wait()

    def test_launch_reraises_start_failures_in_the_caller(self):
        launcher = helper.ParentBoundProcessLauncher(popen=mock.Mock(side_effect=OSError("missing")))

        with self.assertRaisesRegex(OSError, "missing"):
            launcher.launch(["/missing"])

    def test_launcher_restarts_its_thread_after_it_is_gone(self):
        popen = mock.Mock(return_value="process")
        launcher = helper.ParentBoundProcessLauncher(popen=popen)
        dead = threading.Thread(target=lambda: None)
        dead.start()
        dead.join()
        launcher._thread = dead

        self.assertEqual("process", launcher.launch(["/bin/true"], shell=False))
        popen.assert_called_once_with(["/bin/true"], shell=False)
        self.assertTrue(launcher._thread.is_alive())


class AwgUapiSocketTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.directory, True)
        self.path = os.path.join(self.directory, "ozero0.sock")
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        listener.bind(self.path)
        listener.close()

    def remove(self, mode, uid=0):
        os.chmod(self.path, mode)
        info = os.lstat(self.path)
        fake = os.stat_result((stat.S_IFSOCK | mode, *tuple(info)[1:4], uid, *tuple(info)[5:]))
        with (
            mock.patch.object(helper, "ensure_awg_uapi_directory", return_value=self.directory),
            mock.patch.object(helper.os, "lstat", return_value=fake),
        ):
            helper.remove_awg_socket("ozero0")

    def test_root_owned_world_readable_socket_is_removed(self):
        self.remove(0o644)

        self.assertFalse(os.path.lexists(self.path))

    def test_group_or_world_writable_socket_is_not_trusted(self):
        for mode in (0o664, 0o646):
            with self.subTest(mode=oct(mode)):
                with self.assertRaisesRegex(helper.HelperError, "not trusted"):
                    self.remove(mode)
        self.assertTrue(os.path.lexists(self.path))

    def test_socket_owned_by_the_caller_is_not_trusted(self):
        with self.assertRaisesRegex(helper.HelperError, "not trusted"):
            self.remove(0o644, uid=1000)


class TunnelProcessIdentityTest(unittest.TestCase):
    def test_exited_runtime_is_reported_as_unverified_not_as_a_foreign_binary(self):
        with (
            mock.patch.object(helper, "proc_start_ticks", return_value=7),
            mock.patch.object(helper.os, "readlink", side_effect=FileNotFoundError()),
        ):
            self.assertFalse(
                helper.verify_tunnel_process_privileges(4242, 7, 1000, 1000, helper.AWG_GO_PATH, "AmneziaWG"),
            )


if __name__ == "__main__":
    unittest.main()
