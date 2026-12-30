import contextlib
from pathlib import Path
import runpy
import unittest
from unittest import mock


class HandoverFixtureResolverTest(unittest.TestCase):
    def test_restored_request_bypasses_saturated_tunnel_workers(self):
        fixture_path = Path(__file__).with_name("smoke_linux_handover_fixture.py")
        resolver = runpy.run_path(str(fixture_path))["resolver"]
        globals_ = resolver.__globals__
        source = ("127.0.0.1", 12345)
        listener = mock.Mock()
        listener.recvfrom.side_effect = [(b"tunnel query", source), (b"restored query", source), EOFError]
        slots = mock.Mock()
        slots.acquire.return_value = False
        pool = mock.Mock()
        replacements = {
            "socket": mock.Mock(AF_INET=2, SOCK_DGRAM=2, socket=lambda *_: contextlib.nullcontext(listener)),
            "ThreadPoolExecutor": lambda **_: contextlib.nullcontext(pool),
            "threading": mock.Mock(BoundedSemaphore=lambda _: slots),
            "os": mock.Mock(),
            "pwd": mock.Mock(),
            "print": mock.Mock(),
            "dns_state": mock.Mock(side_effect=[(1, 2, 3), None]),
            "answer_restored_query": mock.Mock(return_value=b"restored response"),
        }
        with mock.patch.dict(globals_, replacements), self.assertRaises(EOFError):
            resolver(1000)

        slots.acquire.assert_called_once_with(blocking=False)
        pool.submit.assert_not_called()
        replacements["answer_restored_query"].assert_called_once_with(
            b"restored query", Path("/run/ozero-policy-lab/simulated-dns-state.json")
        )
        listener.sendto.assert_called_once_with(b"restored response", source)
