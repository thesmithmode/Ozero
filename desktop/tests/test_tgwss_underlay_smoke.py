import base64
import unittest

from smoke_tgwss_underlay import parse_helper_ready, validate_websocket_response


class TgwssUnderlaySmokeDiagnosticsTest(unittest.TestCase):
    def test_valid_readiness_returns_a_32_byte_session_token(self):
        expected = bytes(range(32))
        encoded = base64.urlsafe_b64encode(expected).decode("ascii").rstrip("=")

        port, token = parse_helper_ready({"ready": "READY", "port": 4321, "token": encoded})

        self.assertEqual(port, 4321)
        self.assertEqual(bytes(token), expected)
        token[:] = b"\x00" * len(token)

    def test_invalid_readiness_does_not_echo_a_session_token(self):
        token = "session-token-must-not-be-logged"

        with self.assertRaises(RuntimeError) as failure:
            parse_helper_ready({"ready": "READY", "port": 4321, "token": token, "extra": "field"})

        self.assertNotIn(token, str(failure.exception))

    def test_invalid_port_or_token_uses_a_bounded_safe_error(self):
        for result in (
            {"ready": "READY", "port": "invalid", "token": "token-material"},
            {"ready": "READY", "port": 0, "token": "token-material"},
        ):
            with self.subTest(result=result):
                with self.assertRaises(RuntimeError) as failure:
                    parse_helper_ready(result)
                self.assertNotIn("token-material", str(failure.exception))


class TgwssWebSocketResponseTest(unittest.TestCase):
    def test_requires_the_rfc_websocket_accept_value_and_binary_protocol(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        ).encode("ascii")

        self.assertEqual(validate_websocket_response(response, key), "HTTP/1.1 101 Switching Protocols")

    def test_rejects_missing_or_incorrect_websocket_accept(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: wrong\r\n"
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        ).encode("ascii")

        with self.assertRaisesRegex(RuntimeError, "accept value"):
            validate_websocket_response(response, key)

    def test_rejects_a_non_binary_websocket_subprotocol(self):
        key = "dGhlIHNhbXBsZSBub25jZQ=="
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
            "Sec-WebSocket-Protocol: other\r\n\r\n"
        ).encode("ascii")

        with self.assertRaisesRegex(RuntimeError, "binary protocol"):
            validate_websocket_response(response, key)


if __name__ == "__main__":
    unittest.main()
