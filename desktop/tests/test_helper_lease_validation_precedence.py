import unittest

from desktop.tests.helper_source_module import load_helper_with_sources


class HelperLeaseValidationPrecedenceTest(unittest.TestCase):
    def test_journal_extensions_are_validated_in_recovery_order(self):
        helper = load_helper_with_sources("lease_state.py")
        lease_id = "12345678-1234-1234-1234-123456789abc"
        fingerprint = "a" * 64
        cases = (
            (helper.validate_route_state, {"dnsGuardFingerprint": "", "linkIndex": False},
             "The DNS guard fingerprint is invalid"),
            (helper.validate_route_state, {"dnsGuardFingerprint": fingerprint, "linkIndex": False},
             "The DNS guard fingerprint requires its nftables lease"),
            (helper.validate_warp_state, {"dnsGuardFingerprint": "", "policyGroupId": "", "linkIndex": False},
             "The WARP DNS guard fingerprint is invalid"),
            (helper.validate_warp_state, {"dnsGuardFingerprint": fingerprint, "policyGroupId": "", "linkIndex": False},
             "Lease ID is invalid"),
            (helper.validate_warp_state, {"dnsGuardFingerprint": fingerprint, "egressFamilies": [], "linkIndex": False},
             "The route lease link identity is invalid"),
        )
        for validate, state, message in cases:
            with self.subTest(state=state), self.assertRaisesRegex(helper.HelperError, f"^{message}$"):
                validate(state, lease_id)
