import base64
import unittest

from smoke_tgwss_underlay import parse_helper_ready


class TgwssUnderlaySmokeDiagnosticsTest(unittest.TestCase):
    def test_valid_readiness_returns_a_32_byte_session_token(self):
        expected = bytes(range(32))
        encoded = base64.urlsafe_b64encode(expected).decode("ascii").rstrip("=")

        port, token = parse_helper_ready(f"READY 4321 {encoded}")

        self.assertEqual(port, 4321)
        self.assertEqual(bytes(token), expected)
        token[:] = b"\x00" * len(token)

    def test_invalid_readiness_does_not_echo_a_session_token(self):
        token = "session-token-must-not-be-logged"

        with self.assertRaises(RuntimeError) as failure:
            parse_helper_ready(f"READY 4321 {token} unexpected-field")

        self.assertNotIn(token, str(failure.exception))

    def test_invalid_port_or_token_uses_a_bounded_safe_error(self):
        for line in ("READY invalid token-material", "READY 0 token-material"):
            with self.subTest(line=line):
                with self.assertRaises(RuntimeError) as failure:
                    parse_helper_ready(line)
                self.assertNotIn("token-material", str(failure.exception))


if __name__ == "__main__":
    unittest.main()
