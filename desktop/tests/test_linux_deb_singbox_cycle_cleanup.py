from contextlib import redirect_stdout
from io import StringIO
import os
import unittest
from unittest.mock import Mock, patch

from desktop.tests import smoke_linux_deb_live as live


class SingboxCycleCleanupTest(unittest.TestCase):
    def test_https_failure_remains_primary_when_process_cleanup_also_fails(self):
        uid, gid = os.getuid(), os.getgid()
        process = Mock(pid=123)
        helper = {"proc_start_ticks": Mock(return_value=42)}
        output = StringIO()
        with (
            patch.object(live, "reserve_port", return_value=12345),
            patch.object(live.os, "chown"),
            patch.object(live.subprocess, "Popen", return_value=process),
            patch.object(live, "wait_for_singbox"),
            patch.object(live, "check_https", side_effect=ValueError("private HTTPS error")),
            patch.object(live, "stop_singbox", side_effect=RuntimeError("private cleanup error")) as stop,
            redirect_stdout(output),
            self.assertRaises(live.SmokeFailure) as failure,
        ):
            live.singbox_cycle(helper, uid, gid)
        self.assertEqual("native-https", failure.exception.stage)
        stop.assert_called_once_with(helper, process, 42, 12345, require_running=False)
        self.assertEqual("Installed sing-box cleanup: failed stage=native-stop\n", output.getvalue())
