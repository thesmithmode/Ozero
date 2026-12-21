import importlib.util
import io
from pathlib import Path
from types import SimpleNamespace
import threading
import unittest


SMOKE_PATH = Path(__file__).with_name("smoke_singbox_routing_traffic.py")
SPEC = importlib.util.spec_from_file_location("singbox_routing_smoke", SMOKE_PATH)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)

CONNECT_AND_REQUEST = b"\x05\x01\x00\x01\x7f\x00\x00\x01\x00\x50GET / HTTP/1.1\r\n\r\n"


class ScriptedConnection:
    def __init__(self, data):
        self.input = io.BytesIO(data)
        self.output = bytearray()

    def settimeout(self, timeout):
        pass

    def recv(self, count):
        return self.input.read(count)

    def sendall(self, data):
        self.output.extend(data)


class SingboxRoutingSocksAuthTest(unittest.TestCase):
    def handle(self, data, credentials):
        connection = ScriptedConnection(data)
        server = SimpleNamespace(credentials=credentials, marker=b"marker", traffic_received=threading.Event())
        handler = smoke.MarkerHandler.__new__(smoke.MarkerHandler)
        handler.request = connection
        handler.server = server
        handler.handle()
        return bytes(connection.output), server.traffic_received.is_set()

    def test_authenticated_connection_requires_exact_rfc1929_bytes(self):
        greeting = b"\x05\x02\x00\x02"
        auth = b"\x01\x04user\x04pass"
        output, received = self.handle(greeting + auth + CONNECT_AND_REQUEST, (b"user", b"pass"))
        self.assertTrue(output.startswith(b"\x05\x02\x01\x00\x05\x00\x00\x01"))
        self.assertTrue(output.endswith(b"marker"))
        self.assertTrue(received)

        for invalid in (b"\x01\x04user\x04oops", b"\x01\x04oops\x04pass", b"\x02\x04user\x04pass"):
            with self.subTest(invalid=invalid):
                output, received = self.handle(greeting + invalid + CONNECT_AND_REQUEST, (b"user", b"pass"))
                self.assertEqual(b"\x05\x02\x01\x01", output)
                self.assertFalse(received)

    def test_methods_must_match_the_target(self):
        output, received = self.handle(b"\x05\x01\x00", (b"user", b"pass"))
        self.assertEqual(b"\x05\xff", output)
        self.assertFalse(received)
        output, received = self.handle(b"\x05\x01\x02", None)
        self.assertEqual(b"\x05\xff", output)
        self.assertFalse(received)
        output, received = self.handle(b"\x05\x01\x00" + CONNECT_AND_REQUEST, None)
        self.assertTrue(output.startswith(b"\x05\x00\x05\x00\x00\x01"))
        self.assertTrue(output.endswith(b"marker"))
        self.assertTrue(received)


if __name__ == "__main__":
    unittest.main()
