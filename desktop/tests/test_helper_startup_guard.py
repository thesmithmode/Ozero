"""Exact owned startup-gate failure/recovery contracts; actual packets are a separate installed test."""
import contextlib
import copy
import json
import io
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
import uuid


HELPER = Path(__file__).resolve().parents[1] / "linux/ozero-net-helper"
UID = 1001
GUARD = str(uuid.UUID(int=101))
ROUTE = str(uuid.UUID(int=102))
SECOND = str(uuid.UUID(int=103))
TUN = str(uuid.UUID(int=104))
TABLE = "ozero_startup_guard"


def nft_result(args, value=None, *, missing=False, failure=False):
    return subprocess.CompletedProcess(args, 1 if missing or failure else 0,
                                       b"" if value is None else json.dumps(value).encode(),
                                       b"No such file or directory" if missing else
                                       b"Operation not permitted" if failure else b"")


class KernelGate:
    """A strict in-memory command boundary, not evidence of actual packet filtering."""

    def __init__(self, helper):
        self.helper = helper
        self.table = None
        self.generation = 0
        self.commands = []
        self.fail_install = False
        self.fail_delete = False
        self.ruleset = [{"metainfo": {}}]

    def snapshot(self):
        offset = self.generation * 100
        marker = "owner_" + GUARD.replace("-", "")
        # Canonical nft JSON: a table, exact owner marker chain, three hooked
        # base chains, and only two positive loopback exemptions.
        rows = [{"metainfo": {}}, {"table": {
            "family": "inet", "name": TABLE, "handle": offset + 1,
        }}]
        for i, (name, hook, prio) in enumerate((
            (marker, None, None), ("output", "output", 100), ("forward", "forward", 100),
            ("final_egress", "postrouting", 300),
        ), 2):
            row = {"family": "inet", "table": TABLE, "name": name, "handle": offset + i}
            if hook:
                row.update(type="filter", hook=hook, prio=prio, policy="drop")
            rows.append({"chain": row})
        for i, name in enumerate(("output", "final_egress"), 6):
            rows.append({"rule": {
                "family": "inet", "table": TABLE, "chain": name, "handle": offset + i,
                "expr": [{"match": {"op": "==", "left": {"meta": {"key": "oifname"}}, "right": "lo"}},
                         {"accept": None}],
            }})
        return rows

    def command(self, args, input_text=None, stage=None):
        self.commands.append(tuple(args))
        if args == ["-j", "list", "ruleset"]:
            return nft_result(args, {"nftables": self.ruleset})
        if args == ["-j", "list", "table", "inet", TABLE]:
            if self.table is None:
                return nft_result(args, missing=True)
            return nft_result(args, {"nftables": self.table})
        if args == ["-f", "-"]:
            if self.table is not None or self.fail_install:
                return nft_result(args, failure=True)
            if input_text != self.helper["startup_guard_ruleset"](GUARD):
                raise AssertionError("unexpected positive startup permissions")
            self.generation += 1
            self.table = self.snapshot()
            return nft_result(args)
        if self.table is not None and args == [
            "delete", "table", "inet", "handle", str(self.table[1]["table"]["handle"]),
        ]:
            if self.fail_delete:
                return nft_result(args, failure=True)
            self.table = None
            return nft_result(args)
        raise AssertionError("unexpected nft operation: " + repr(args))


class StartupGuardFixture(unittest.TestCase):
    def setUp(self):
        functions = runpy.run_path(str(HELPER))
        self.h = functions["start_startup_guard"].__globals__
        self.error = self.h["HelperError"]
        self.state = {}
        self.writes = []
        self.removals = []
        self.kernel = KernelGate(self.h)
        self.manifests = [{"pid": os.getpid(), "uid": UID, "startTicks": 55, "leaseIds": [GUARD]}]
        self.path = tempfile.TemporaryDirectory()
        self.addCleanup(self.path.cleanup)

        def write(state, create=False):
            self.h["validate_state"](state, state["uuid"])
            if create and state["uuid"] in self.state:
                raise AssertionError("unexpected duplicate journal")
            self.state[state["uuid"]] = copy.deepcopy(state)
            self.writes.append(copy.deepcopy(state))

        def read(lease_id):
            return copy.deepcopy(self.state.get(lease_id))

        def remove(lease_id):
            self.removals.append(lease_id)
            self.state.pop(lease_id)

        self.original_write = write
        self.original_route_proof = self.h["require_startup_route_guard"]
        self.original_preflight = self.h["validate_route_network_state"]
        self.write = Mock(side_effect=write)
        self.preflight = Mock()
        self.route_proof = Mock()
        self.globals = patch.dict(self.h, {
            "write_state": self.write, "read_state": read, "remove_state": remove,
            "lease_files": lambda: list(self.state), "state_path": lambda lease: str(Path(self.path.name) / lease),
            "proc_start_ticks": lambda pid: 55 if pid == os.getpid() else None,
            "read_broker_manifests": lambda: copy.deepcopy(self.manifests),
            "validate_installed_executable": Mock(), "validate_route_network_state": self.preflight,
            "require_startup_route_guard": self.route_proof, "run_nft": self.kernel.command,
        })
        self.globals.start()
        self.addCleanup(self.globals.stop)

    def start(self):
        self.h["start_startup_guard"](GUARD, UID)

    def route(self, lease_id=ROUTE):
        return {"uuid": lease_id, "uid": UID, "mode": "routes", "startupGuardUuid": GUARD}

    def require_blocked(self):
        state = self.state[GUARD]
        self.assertEqual(state["guardStatus"], "blocked")
        self.assertEqual(state["phase"], "active")
        self.assertIsNone(state["routeUuid"])
        self.assertIsNotNone(self.kernel.table)
        self.h["require_startup_guard_blocked"](GUARD, UID)


class StartupGuardTest(StartupGuardFixture):
    def test_wal_precedes_install_and_full_deny_only_kernel_readback(self):
        self.start()
        self.preflight.assert_called_once_with(None, before_tunnel=True, early_capture=True)
        self.assertEqual([row["guardStatus"] for row in self.writes], ["creating", "blocked"])
        self.require_blocked()
        rules = self.h["startup_guard_ruleset"](GUARD)
        self.assertIn("create table inet", rules)
        self.assertEqual(rules.count("policy drop"), 3)
        self.assertEqual(rules.count('meta oifname "lo" accept'), 2)
        self.assertNotIn("uid", rules)
        self.assertNotIn("mark", rules)

    def test_two_candidate_handoffs_rearm_before_route_teardown(self):
        self.start()
        signatures = []
        for lease_id in (ROUTE, SECOND):
            self.require_blocked()
            signatures.append(self.state[GUARD]["fingerprint"])
            route = self.route(lease_id)
            self.h["handoff_startup_guard"](route)
            self.assertEqual(self.state[GUARD]["guardStatus"], "handed-off")
            self.assertEqual(self.state[GUARD]["routeUuid"], lease_id)
            self.assertIsNone(self.kernel.table)
            self.h["rearm_startup_guard"](route)
            self.require_blocked()
        self.assertNotEqual(*signatures)
        self.assertEqual(self.route_proof.call_count, 2)
        self.h["stop_startup_guard"](self.state[GUARD])
        self.assertFalse(self.state)
        self.assertIsNone(self.kernel.table)

    def test_foreign_pending_manifest_and_stale_own_manifest_do_not_mutate(self):
        for manifests in ([],
                          [{"pid": os.getpid(), "uid": UID, "startTicks": 54, "leaseIds": [GUARD]}],
                          [{"pid": os.getpid(), "uid": UID, "startTicks": 55, "leaseIds": [GUARD, SECOND]}],
                          [*self.manifests, {"pid": 77, "uid": UID, "startTicks": 2, "leaseIds": [SECOND]}]):
            with self.subTest(manifests=manifests):
                self.manifests = manifests
                with self.assertRaises(self.error):
                    self.start()
                self.assertFalse(self.writes)
                self.assertFalse(self.kernel.commands)

    def test_foreign_route_refused_before_packet_guard_creation(self):
        self.preflight.side_effect = self.error("foreign VPN")
        with self.assertRaisesRegex(self.error, "foreign VPN"):
            self.start()
        self.assertFalse(self.kernel.commands)
        self.assertFalse(self.writes)

    def test_nft_flowtable_preflight_refuses_no_root_journal_or_table(self):
        self.kernel.ruleset.append({"flowtable": {"name": "foreign"}})
        with self.assertRaisesRegex(self.error, "cannot protect"):
            self.start()
        self.assertFalse(self.writes)
        self.assertIsNone(self.kernel.table)

    def test_existing_leases_broker_identity_and_exact_table_refuse_creation(self):
        state_path = Path(self.path.name) / GUARD
        state_path.touch()
        with self.assertRaisesRegex(self.error, "with this ID"):
            self.start()
        state_path.unlink()
        self.state[SECOND] = {"mode": "hev", "uid": UID}
        with self.assertRaisesRegex(self.error, "already active"):
            self.start()
        self.state.clear()
        with patch.dict(self.h, {"proc_start_ticks": lambda pid: None}):
            with self.assertRaisesRegex(self.error, "broker identity"):
                self.start()
        self.kernel.generation = 1
        self.kernel.table = self.kernel.snapshot()
        with self.assertRaisesRegex(self.error, "already exists"):
            self.start()
        self.assertFalse(self.writes)
        self.assertFalse(any(cmd[0] == "delete" for cmd in self.kernel.commands))

    def test_ambiguous_nft_inspection_refuses_stop_without_deleting(self):
        self.start()
        original = copy.deepcopy(self.kernel.table)
        malformed = [nft_result([], failure=True), nft_result([], {"nftables": {}}),
                     nft_result([], {"nftables": [*original[:2], *original[2:-1], {"set": {}}]})]
        for change in ({"handle": True}, {"family": "ip"}):
            entries = copy.deepcopy(original)
            entries[1]["table"].update(change)
            malformed.append(nft_result([], {"nftables": entries}))
        for reply in malformed:
            inspector = Mock(return_value=reply)
            with self.subTest(reply=reply), patch.dict(self.h, {"run_nft": inspector}):
                with self.assertRaises(self.error):
                    self.h["stop_startup_guard"](copy.deepcopy(self.state[GUARD]))
                inspector.assert_called_once()
        self.assertFalse(self.removals)
        self.assertEqual(self.state[GUARD]["phase"], "stopping")
        self.assertEqual(self.state[GUARD]["guardStatus"], "blocked")
        self.assertEqual(self.kernel.table, original)
        self.h["stop_startup_guard"](self.state[GUARD])
        self.assertFalse(self.state)

    def test_first_create_readback_failure_and_absent_table_cleanup(self):
        with patch.dict(self.h, {"startup_guard_snapshot": Mock(side_effect=[None, None, None])}):
            with self.assertRaisesRegex(self.error, "could not be verified"):
                self.start()
        self.assertEqual(self.state[GUARD]["guardStatus"], "creating")
        with self.assertRaisesRegex(self.error, "already exists"):
            self.h["install_startup_guard_table"](self.state[GUARD])
        self.kernel.table = None
        with self.assertRaisesRegex(self.error, "disappeared"):
            self.h["remove_startup_guard_table"](self.state[GUARD])
        self.h["stop_startup_guard"](self.state[GUARD])
        self.assertFalse(self.state)

    def test_preflight_before_owned_tun_never_claims_existing_interface_or_handover(self):
        for interface, options in (("ozero-sbox", {}), (None, {"allow_managed_vpn_handover": True}),
                                   (None, {"owned_classifier_auxiliary": [{"priority": 1000}]})):
            with self.subTest(interface=interface, options=options), self.assertRaisesRegex(self.error, "must not claim"):
                self.original_preflight(interface, before_tunnel=True, **options)
        inspect = Mock(return_value=[])
        with patch.dict(self.h, {"query_ip_json": inspect, "describe_main_route_conflict": Mock(return_value=None),
                                "describe_fakeip_address_conflict": Mock(return_value=None),
                                "conflicting_resolved_dns_tunnel": Mock(return_value=None)}):
            self.original_preflight(None, before_tunnel=True)
        self.assertEqual(inspect.call_count, 6)
        self.assertFalse(self.writes)

    def test_guarded_session_dispatch_and_route_request_preserve_exact_guard_identity(self):
        with patch.dict(self.h, {"lease_lock": Mock(return_value=contextlib.nullcontext())}):
            start = self.h["start_session_lease"]
            lease = start(GUARD, UID, UID, {"mode": "startup-guard"}, threading.Event(), None)
            self.assertEqual(lease.result, {"ready": "READY"})
            self.assertTrue(lease.startup_guard)
            self.require_blocked()
            request = {"version": 1, "mode": "routes", "interfaceName": "ozero-sbox",
                       "addresses": self.h["POLICY_TUN_ADDRESSES"], "mtu": 1280, "fwmark": 438,
                       "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                       "bypassRoutes": [], "externalTunnel": True, "startupGuardId": GUARD}
            validated = self.h["validate_session_start_payload"](request, UID)
            self.assertEqual(validated["startupGuardId"], GUARD)
            # Admission occurred while no competing VPN existed; a later
            # handover is not covered by that consent and must never mutate it.
            with self.assertRaisesRegex(self.error, "later foreign VPN handover"):
                self.h["validate_session_start_payload"](
                    dict(
                        request,
                        consentHandover=True,
                        handoverIdentity={"interfaceName": "karing0", "interfaceIndex": 7, "manager": "network-manager"},
                    ),
                    UID,
                )
            with patch.dict(self.h, {"ensure_no_route_lease": Mock(), "find_active_singbox_tun_lease": Mock()}):
                plan = {k: v for k, v in validated.items() if k != "startupGuardId"}
                with self.assertRaisesRegex(self.error, "later foreign VPN handover"):
                    self.h["start_routes"](ROUTE, UID, dict(plan, consentHandover=True), startup_guard_id=GUARD)
                self.h["find_active_singbox_tun_lease"].assert_not_called()
            routes, classifier, tun = Mock(), Mock(return_value=Mock()), Mock()
            event = threading.Event()
            with patch.dict(self.h, {"start_routes": routes, "start_singbox_run_lease": classifier,
                                    "start_singbox_tun": tun}):
                tun_request = {"mode": "singbox-tun", "parentLeaseId": None}
                start(TUN, UID, UID, tun_request, event, None)
                tun.assert_called_once_with(TUN, UID, UID, tun_request, startup_guard_id=GUARD)
                start(ROUTE, UID, UID, validated, event, None)
                expected = {k: v for k, v in validated.items() if k != "startupGuardId"}
                routes.assert_called_once_with(ROUTE, UID, expected, event, startup_guard_id=GUARD)
                run = {"mode": "singbox-run", "bridgeInterface": None}
                self.assertIs(start(SECOND, UID, UID, run, event, None), classifier.return_value)
                classifier.assert_called_once_with(SECOND, UID, UID, run, event, startup_guard_id=GUARD)
            lease.stop()
            self.assertFalse(self.state)
        self.assertIsNone(self.kernel.table)

    def test_unknown_guard_ownership_and_extra_permission_cannot_be_deleted(self):
        self.start()
        original = copy.deepcopy(self.kernel.table)
        for mutate in (
            lambda entries: entries[2]["chain"].update(name="owner_foreign"),
            lambda entries: entries.append(copy.deepcopy(entries[-1])),
            lambda entries: entries[-1]["rule"]["expr"][0]["match"].update(right="eth0"),
            lambda entries: entries[3]["chain"].update(policy="accept"),
            lambda entries: entries[1]["table"].update(handle=99),
        ):
            with self.subTest(mutate=mutate):
                self.kernel.table = copy.deepcopy(original)
                mutate(self.kernel.table)
                with self.assertRaises(self.error):
                    self.h["stop_startup_guard"](copy.deepcopy(self.state[GUARD]))
                self.assertIsNotNone(self.kernel.table)
                self.assertFalse(self.removals)
                self.assertFalse(any(cmd[0] == "delete" for cmd in self.kernel.commands))
        self.kernel.table = original
        self.h["stop_startup_guard"](self.state[GUARD])
        self.assertFalse(self.state)


class StartupGuardRouteHandoffTest(StartupGuardFixture):
    def test_handoff_requires_actual_route_proof_before_table_delete(self):
        self.start()
        self.route_proof.side_effect = self.error("missing route guard")
        with self.assertRaisesRegex(self.error, "missing route guard"):
            self.h["handoff_startup_guard"](self.route())
        self.require_blocked()
        self.assertFalse(any(cmd[0] == "delete" for cmd in self.kernel.commands))

    def test_failed_handoff_removal_still_has_packet_protection(self):
        self.start()
        self.kernel.fail_delete = True
        with self.assertRaisesRegex(self.error, "could not be removed"):
            self.h["handoff_startup_guard"](self.route())
        self.assertEqual(self.state[GUARD]["guardStatus"], "handoff")
        self.assertIsNotNone(self.kernel.table)
        self.h["rearm_startup_guard"](self.route())
        self.require_blocked()

    def test_crash_after_delete_before_handoff_commit_recreates_packet_guard(self):
        self.start()

        def interrupted(state, create=False):
            if state["guardStatus"] == "handed-off":
                raise self.error("interrupted state commit")
            self.original_write(state, create)

        self.write.side_effect = interrupted
        with self.assertRaisesRegex(self.error, "interrupted state commit"):
            self.h["handoff_startup_guard"](self.route())
        self.assertEqual(self.state[GUARD]["guardStatus"], "handoff")
        self.assertIsNone(self.kernel.table)
        self.write.side_effect = self.original_write
        self.h["rearm_startup_guard"](self.route())
        self.require_blocked()

    def test_rearm_failure_cannot_mark_protection_present_or_release_the_route(self):
        self.start()
        self.h["handoff_startup_guard"](self.route())
        self.kernel.fail_install = True
        with self.assertRaisesRegex(self.error, "could not be installed"):
            self.h["rearm_startup_guard"](self.route())
        self.assertEqual(self.state[GUARD]["guardStatus"], "rearming")
        self.assertIsNone(self.kernel.table)
        self.assertFalse(self.removals)
        self.kernel.fail_install = False
        self.h["rearm_startup_guard"](self.route())
        self.require_blocked()

    def test_rearm_commit_failure_recovers_the_exact_already_installed_table(self):
        self.start()
        self.h["handoff_startup_guard"](self.route())

        def interrupted(state, create=False):
            if state["guardStatus"] == "blocked":
                raise self.error("interrupted rearm commit")
            self.original_write(state, create)

        self.write.side_effect = interrupted
        with self.assertRaisesRegex(self.error, "interrupted rearm commit"):
            self.h["rearm_startup_guard"](self.route())
        self.assertEqual(self.state[GUARD]["guardStatus"], "rearming")
        generation = self.kernel.generation
        self.write.side_effect = self.original_write
        self.h["rearm_startup_guard"](self.route())
        self.assertEqual(self.kernel.generation, generation)
        self.require_blocked()

    def test_different_route_and_same_name_new_guard_cannot_take_handoff(self):
        self.start()
        self.h["handoff_startup_guard"](self.route())
        with self.assertRaisesRegex(self.error, "does not own"):
            self.h["rearm_startup_guard"](self.route(SECOND))
        self.kernel.generation += 1
        self.kernel.table = self.kernel.snapshot()
        with self.assertRaisesRegex(self.error, "appeared"):
            self.h["rearm_startup_guard"](self.route())
        self.assertFalse(self.removals)

    def test_stop_refuses_dependent_leases_or_pending_handoff(self):
        self.start()
        self.state[TUN] = {"uid": UID, "mode": "hev", "uuid": TUN}
        with self.assertRaisesRegex(self.error, "candidate leases"):
            self.h["stop_startup_guard"](self.state[GUARD])
        self.require_blocked()
        self.state.pop(TUN)
        self.h["handoff_startup_guard"](self.route())
        with self.assertRaisesRegex(self.error, "handoff"):
            self.h["stop_startup_guard"](self.state[GUARD])
        self.h["rearm_startup_guard"](self.route())
        self.h["stop_startup_guard"](self.state[GUARD])
        self.assertFalse(self.state)

    def test_foreign_live_broker_cannot_stop_guard_before_candidate_journal(self):
        self.start()
        guard = self.state[GUARD]
        owner_pid = guard["brokerPid"]
        original_writes = len(self.writes)
        with patch.dict(self.h, {"proc_start_ticks": lambda pid: 55 if pid == owner_pid else None}):
            with patch.object(os, "getpid", return_value=owner_pid + 1):
                with self.assertRaisesRegex(self.error, "another live broker"):
                    self.h["stop_startup_guard"](copy.deepcopy(guard))
        self.assertEqual(len(self.writes), original_writes)
        self.require_blocked()
        # A dead original PID (or a different start tick) is recoverable.
        with patch.dict(self.h, {"proc_start_ticks": lambda pid: 99}):
            with patch.object(os, "getpid", return_value=owner_pid + 1):
                self.h["stop_startup_guard"](copy.deepcopy(guard))
        self.assertFalse(self.state)
        self.assertIsNone(self.kernel.table)

    def test_policy_tun_admission_excludes_only_its_exact_blocked_broker_guard(self):
        self.start()
        validate = self.h["validate_singbox_parent_lease"]
        with self.assertRaisesRegex(self.error, "target lease is required"):
            validate(None, UID)
        self.assertIsNone(validate(None, UID, startup_guard_id=GUARD))
        request = {"mode": "singbox-tun", "interfaceName": "ozero-sbox",
                   "addresses": self.h["POLICY_TUN_ADDRESSES"], "mtu": self.h["POLICY_TUN_MTU"]}
        run_ip = Mock()
        with patch.dict(self.h, {"lease_lock": Mock(return_value=contextlib.nullcontext()),
                                 "run_ip": run_ip, "ensure_singbox_tun_interface": Mock()}), \
                patch.object(os.path, "lexists", return_value=False):
            self.h["start_session_lease"](TUN, UID, UID, request, threading.Event(), None)
        run_ip.assert_any_call(["tuntap", "add", "dev", "ozero-sbox", "mode", "tun",
                                "user", str(UID), "group", str(UID)])
        self.assertIsNone(self.state[TUN]["parentUuid"])
        self.require_blocked()
        self.state.pop(TUN)
        for parent, uid, guard in ((None, UID + 1, GUARD), (None, UID, SECOND), (SECOND, UID, GUARD)):
            with self.subTest(parent=parent, uid=uid, guard=guard), self.assertRaises(self.error):
                validate(parent, uid, startup_guard_id=guard)
        self.state[SECOND] = {"uuid": SECOND, "uid": UID, "mode": "hev", "phase": "active"}
        with self.assertRaisesRegex(self.error, "target lease is required"):
            validate(None, UID, startup_guard_id=GUARD)
        self.state.pop(SECOND)
        self.state[GUARD]["brokerStartTicks"] += 1
        with self.assertRaisesRegex(self.error, "another broker"):
            validate(None, UID, startup_guard_id=GUARD)

    def test_exact_same_broker_only_and_no_unscoped_provider_bootstrap(self):
        self.start()
        admission = self.h["startup_guard_for_broker"]
        for mode in ("hev", "byedpi"):
            admission(UID, mode)
        admission(UID, "routes", GUARD)
        admission(UID, "singbox-tun", request={"parentLeaseId": None})
        admission(UID, "singbox-run", request={"bridgeInterface": None})
        for mode, request in (
            ("singbox-tun", {"parentLeaseId": TUN}),
            ("singbox-tun", {"parentLeaseIds": [TUN]}),
            ("singbox-run", {"bridgeInterface": "ozero-fptn"}),
        ):
            with self.subTest(mode=mode, request=request), self.assertRaises(self.error):
                admission(UID, mode, request=request)
        for mode in ("warp", "singbox-tun", "singbox-run", "fptn-tun", "urnetwork-tun", "warp-full-egress"):
            with self.subTest(mode=mode), self.assertRaisesRegex(self.error, "scoped startup transport"):
                admission(UID, mode)
        for uid, mode, guard in ((UID + 1, "hev", None), (UID, "routes", SECOND), (UID, "routes", None)):
            with self.subTest(uid=uid, mode=mode, guard=guard), self.assertRaises(self.error):
                admission(uid, mode, guard)
        self.state[GUARD]["brokerStartTicks"] += 1
        with self.assertRaisesRegex(self.error, "another broker"):
            admission(UID, "hev")

    def test_blocked_admission_and_rearm_require_exact_owner_and_live_fingerprint(self):
        guard_for = self.h["startup_guard_for_broker"]
        with self.assertRaisesRegex(self.error, "unavailable"):
            guard_for(UID, "routes", GUARD)
        self.start()
        self.state[SECOND] = dict(self.state[GUARD], uuid=SECOND)
        with self.assertRaisesRegex(self.error, "More than one"):
            guard_for(UID, "hev")
        self.state.pop(SECOND)
        with self.assertRaisesRegex(self.error, "unavailable"):
            self.h["owned_startup_guard"](GUARD, UID + 1)
        rearm = self.h["rearm_startup_guard"]
        rearm({"uid": UID})
        rearm(self.route())
        self.require_blocked()
        self.kernel.table = None
        with self.assertRaisesRegex(self.error, "no longer intact"):
            rearm(self.route())
        self.assertEqual(self.state[GUARD]["guardStatus"], "blocked")

    def test_hev_handoff_requires_full_routes_dns_and_exact_parent(self):
        self.start()
        plan = {"interfaceName": "ozero0", "externalTunnel": False, "bridgeRouteTables": []}
        route = dict(self.route(), phase="active", plan=plan, tunnelUuid=TUN, linkIndex=42, applied=[])
        ensure = Mock()
        full = Mock()
        parent = Mock(return_value={"uuid": TUN})
        with patch.dict(self.h, {"planned_route_operations": Mock(return_value=[]),
                                "tunnel_link_matches": Mock(return_value=True), "find_active_hev_lease": parent,
                                "ensure_tun_interface": ensure, "require_retained_guard_family": full,
                                "require_retained_dns_guard": Mock()}):
            self.original_route_proof(route)
            parent.assert_called_once_with(UID, "ozero0")
            ensure.assert_called_once_with("ozero0", plan)
            self.assertEqual(full.call_count, 2)
            for changed in (dict(route, tunnelUuid=SECOND), dict(route, phase="starting"),
                            dict(route, plan=dict(plan, externalTunnel=True))):
                with self.subTest(changed=changed), self.assertRaises(self.error):
                    self.original_route_proof(changed)
            self.assertEqual(full.call_count, 2)

    def test_real_route_rollback_refuses_to_remove_any_operation_if_rearm_fails(self):
        self.start()
        self.h["handoff_startup_guard"](self.route())
        self.kernel.fail_install = True
        route = dict(self.route(), phase="active", applied=[{"kind": "tunnel_rule", "family": 4}])
        remove = Mock()
        with patch.dict(self.h, {"remove_route_operation": remove}):
            with self.assertRaisesRegex(self.error, "could not be installed"):
                self.h["rollback_routes"](route)
        remove.assert_not_called()
        self.assertEqual(route["phase"], "active")
        self.assertEqual(len(route["applied"]), 1)
        self.assertEqual(self.state[GUARD]["guardStatus"], "rearming")

    def test_real_route_proof_requires_exact_local_classifier_and_dual_family_auxiliary(self):
        self.start()
        plan = {"interfaceName": "ozero-sbox", "externalTunnel": True, "bridgeRouteTables": []}
        route = dict(self.route(), phase="active", tunnelUuid=TUN, linkIndex=42, plan=plan,
                     applied=[{"kind": "tunnel_rule", "family": 4}])
        parent = {"uuid": TUN, "addresses": self.h["POLICY_TUN_ADDRESSES"], "classifierUuid": SECOND,
                  "classifierAuxiliary": {"table": 20282, "linkIndex": 42}}
        aux = {"priority": 10000, "src": "all", "oif": "ozero-sbox", "table": "20282"}
        full = Mock()
        dns = Mock()
        parent_lookup = Mock(return_value=parent)
        auxiliary = Mock(return_value=([aux], [["-6", "rule"], ["-6", "route"]]))
        with patch.dict(self.h, {
            "planned_route_operations": Mock(return_value=route["applied"]),
            "tunnel_link_matches": Mock(return_value=True), "find_active_singbox_tun_lease": parent_lookup,
            "ensure_singbox_tun_interface": Mock(), "prepare_classifier_auxiliary_cleanup": auxiliary,
            "require_retained_guard_family": full, "require_retained_dns_guard": dns,
            "verify_tunnel_process_privileges": Mock(return_value=True),
        }):
            with self.assertRaisesRegex(self.error, "actual ready classifier generation"):
                self.original_route_proof(route)
            full.assert_not_called()
            ready = {"uuid": SECOND, "tunnelUuid": TUN, "pid": os.getpid(), "startTicks": 55, "gid": UID}
            self.h["update_startup_classifier_ready"](GUARD, UID, ready)
            self.original_route_proof(route)
            with patch.dict(self.h, {"proc_start_ticks": lambda pid: 56}):
                with self.assertRaisesRegex(self.error, "actual ready classifier generation"):
                    self.original_route_proof(route)
            with patch.dict(self.h, {"verify_tunnel_process_privileges": Mock(return_value=False)}):
                with self.assertRaisesRegex(self.error, "actual ready classifier generation"):
                    self.original_route_proof(route)
            self.assertEqual(full.call_args_list[0].kwargs, {"interface_name": "ozero-sbox"})
            self.assertEqual(full.call_args_list[1].kwargs, {"interface_name": "ozero-sbox", "bridge_rules": [aux]})
            dns.assert_called_once_with(route)
            for change in ({"classifierUuid": None}, {"uuid": SECOND}, {"parentUuid": SECOND}):
                parent_lookup.return_value = {**parent, **change}
                with self.subTest(change=change), self.assertRaises(self.error):
                    self.original_route_proof(route)
            parent_lookup.return_value = parent
            auxiliary.return_value = ([], [])
            with self.assertRaisesRegex(self.error, "complete classifier auxiliary"):
                self.original_route_proof(route)
            self.assertEqual(full.call_count, 2)


class StartupGuardBrokerTest(StartupGuardFixture):
    def broker(self, stop_handler=None):
        return self.h["SessionBroker"](UID, UID, -1, io.StringIO(), error_output=io.StringIO(),
                                       stop_handler=stop_handler, persistent_recovery=False)

    def test_broker_guard_transition_reserves_admission_in_both_directions(self):
        broker = self.broker()
        broker._track_worker = Mock(return_value=Mock())
        broker._handle_start("guard-start", GUARD, {"mode": "startup-guard"})
        self.assertIn(GUARD, broker._pending)
        broker._handle_start("candidate-start", TUN, {"mode": "hev"})
        self.assertNotIn(TUN, broker._pending)
        self.assertEqual(broker._track_worker.call_count, 1)
        broker._pending.clear()
        broker._leases[GUARD] = self.h["SessionBrokerLease"]({"ready": "READY"}, Mock(), startup_guard=True)
        broker._stopping.add(GUARD)
        broker._handle_start("late-candidate", TUN, {"mode": "hev"})
        self.assertNotIn(TUN, broker._pending)
        self.assertEqual(broker._track_worker.call_count, 1)

    def test_guarded_candidate_starts_are_serialized_before_classifier_ready(self):
        broker = self.broker()
        broker._track_worker = Mock(return_value=Mock())
        broker._leases[GUARD] = self.h["SessionBrokerLease"]({"ready": "READY"}, Mock(), startup_guard=True)
        broker._handle_start("classifier-claim", TUN, {"mode": "singbox-run"})
        self.assertIn(TUN, broker._pending)
        broker._handle_start("premature-route", ROUTE, {"mode": "routes", "startupGuardId": GUARD})
        self.assertNotIn(ROUTE, broker._pending)
        broker._track_worker.assert_called_once()
        broker._pending.clear()
        broker._handle_start("actual-ready-route", ROUTE, {"mode": "routes", "startupGuardId": GUARD})
        self.assertIn(ROUTE, broker._pending)
        self.assertEqual(broker._track_worker.call_count, 2)
        broker._pending.clear()
        broker._stopping.add(TUN)
        broker._handle_start("new-candidate-during-stop", SECOND, {"mode": "hev"})
        self.assertNotIn(SECOND, broker._pending)
        self.assertEqual(broker._track_worker.call_count, 2)

    def test_broker_stop_guard_refuses_candidate_pending_or_in_memory_owner(self):
        broker = self.broker()
        broker._track_worker = Mock(return_value=Mock())
        guard = self.h["SessionBrokerLease"]({"ready": "READY"}, Mock(), startup_guard=True)
        broker._leases[GUARD] = guard
        broker._pending[TUN] = self.h["_PendingBrokerStart"]("start", TUN, "hev")
        broker._handle_stop("guard-stop", GUARD)
        broker._track_worker.assert_not_called()
        self.assertIn(GUARD, broker._leases)
        broker._pending.clear()
        broker._leases[TUN] = self.h["SessionBrokerLease"]({}, Mock())
        broker._handle_stop("guard-stop-retry", GUARD)
        broker._track_worker.assert_not_called()
        self.assertIn(GUARD, broker._leases)
        broker._leases.pop(TUN)
        broker._handle_stop("guard-stop-final", GUARD)
        broker._track_worker.assert_called_once()

    def test_broker_eof_keeps_guard_if_an_earlier_candidate_cannot_retire(self):
        order = []
        def stop(lease_id, uid, lease):
            order.append(lease_id)
            if lease_id == TUN:
                raise self.error("retained candidate")
        broker = self.broker(stop)
        broker._leases[GUARD] = self.h["SessionBrokerLease"]({"ready": "READY"}, Mock(), startup_guard=True)
        broker._leases[TUN] = self.h["SessionBrokerLease"]({}, Mock())
        broker._close_owned_leases()
        self.assertEqual(order, [TUN])
        self.assertTrue(broker._cleanup_failed)
        self.assertIn(GUARD, broker._leases)

    def test_deferred_route_binding_refuses_foreign_owner_and_native_parent(self):
        self.start()
        state = {"uuid": TUN, "mode": "singbox-tun", "uid": UID}
        binding = self.h["startup_bound_policy_route"]
        self.assertIsNone(binding(state, UID, GUARD))
        route = dict(self.route(), tunnelUuid=TUN, phase="active")
        self.state[ROUTE] = route
        self.assertEqual(binding(state, UID, GUARD), route)
        for changes in ({"uid": UID + 1}, {"phase": "starting"}, {"tunnelUuid": SECOND}, {"startupGuardUuid": SECOND}):
            self.state[ROUTE] = {**route, **changes}
            with self.subTest(changes=changes), self.assertRaisesRegex(self.error, "does not own"):
                binding(state, UID, GUARD)
        self.state[ROUTE] = route
        with self.assertRaisesRegex(self.error, "native Bridge"):
            binding({**state, "parentUuid": SECOND}, UID, GUARD)
        self.state[SECOND] = dict(route, uuid=SECOND)
        with self.assertRaisesRegex(self.error, "exactly one"):
            binding(state, UID, GUARD)

    def test_route_first_keeps_gate_until_classifier_is_attached(self):
        self.start()
        plan = self.h["validate_routes_request"]({
            "version": 1, "mode": "routes", "interfaceName": "ozero-sbox",
            "addresses": self.h["POLICY_TUN_ADDRESSES"], "mtu": 1280, "fwmark": 438,
            "tunnelRoutes": ["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
            "bypassRoutes": [], "externalTunnel": True,
        })
        parent = {"uuid": TUN, "linkIndex": 42}
        add = Mock()
        handoff = Mock()
        with patch.dict(self.h, {
            "ensure_no_route_lease": Mock(), "find_active_singbox_tun_lease": Mock(return_value=parent),
            "ensure_singbox_tun_interface": Mock(), "validate_policy_group_route_plan": Mock(),
            "ensure_tun_interface": Mock(), "validate_bridge_route_tables_available": Mock(),
            "find_owned_full_warp_relay": Mock(return_value=None),
            "prepare_classifier_auxiliary_cleanup": Mock(return_value=([], [])),
            "tunnel_link_index": Mock(return_value=42), "add_route_operation": add,
            "handoff_startup_guard": handoff,
        }):
            self.h["start_routes"](ROUTE, UID, plan, startup_guard_id=GUARD)
            self.assertEqual(self.state[ROUTE]["phase"], "active")
            self.assertEqual(self.state[ROUTE]["startupGuardUuid"], GUARD)
            handoff.assert_not_called()
            self.require_blocked()
            self.assertGreater(add.call_count, 0)
            self.state.pop(ROUTE)
            parent["classifierUuid"] = SECOND
            self.h["start_routes"](str(uuid.UUID(int=105)), UID, plan, startup_guard_id=GUARD)
            handoff.assert_called_once()

    def test_deferred_classifier_handoff_requires_exact_ready_owner_and_route(self):
        self.start()
        parent = {"uuid": TUN, "addresses": self.h["POLICY_TUN_ADDRESSES"]}
        attached = {**parent, "classifierUuid": SECOND}
        route = dict(self.route(), tunnelUuid=TUN, phase="active")
        self.state[ROUTE] = route
        self.route_proof.return_value = None
        process = Mock(pid=1234)
        process.poll.return_value = None
        lookup = Mock(side_effect=[parent, attached])
        wait = Mock(return_value=True)
        cleanup = Mock()

        def ready(*args):
            self.require_blocked()
            return True

        wait.side_effect = ready
        with patch.dict(self.h, {
            "validate_installation": Mock(), "lease_lock": Mock(return_value=contextlib.nullcontext()),
            "validate_singbox_run_leases": lookup,
            "claim_singbox_classifier": Mock(return_value=attached),
            "classifier_config_with_owned_route_table": lambda config, _: config,
            "start_singbox_process": Mock(return_value=(process, 55)),
            "wait_for_singbox_process_privileges": wait,
            "proc_start_ticks": lambda pid: 55 if pid in (1234, os.getpid()) else None,
            "monitor_managed_process": Mock(return_value=None),
            "terminate_started_process": cleanup,
        }):
            request = {"config": json.dumps({"inbounds": [{"address": parent["addresses"]}]}), "bridgeInterface": None}
            lease = self.h["start_singbox_run_lease"](SECOND, UID, UID, request, threading.Event(),
                                                     startup_guard_id=GUARD)
            self.assertEqual(lease.result["pid"], 1234)
            self.assertEqual(self.state[GUARD]["readyClassifier"],
                             {"uuid": SECOND, "tunnelUuid": TUN, "pid": 1234, "startTicks": 55, "gid": UID})
            self.assertEqual(self.state[GUARD]["guardStatus"], "handed-off")
            self.assertIsNone(self.kernel.table)
            self.route_proof.assert_called_once_with(route)
            self.h["rearm_startup_guard"](route)
            lookup.side_effect = [parent, {**attached, "classifierUuid": GUARD}]
            with self.assertRaisesRegex(self.error, "owner changed"):
                self.h["start_singbox_run_lease"](SECOND, UID, UID, request, threading.Event(),
                                                 startup_guard_id=GUARD)
            self.require_blocked()
            cleanup.assert_called_once_with(process)

    def test_strict_guard_state_and_broker_request_validation(self):
        self.start()
        validate = self.h["validate_state"]
        state = self.state[GUARD]
        for changes in ({"phase": []}, {"phase": "starting"}, {"uid": True}, {"brokerPid": 1},
                        {"fingerprint": None}, {"routeUuid": ROUTE}, {"guardStatus": "unknown"},
                        {"guardStatus": "creating"}, {"guardStatus": "creating", "fingerprint": None},
                        {"readyClassifier": {"uuid": SECOND, "tunnelUuid": TUN, "pid": True, "startTicks": 55, "gid": UID}},
                        {"readyClassifier": {"uuid": GUARD, "tunnelUuid": TUN, "pid": 1234, "startTicks": 55, "gid": UID}},
                        {"guardStatus": "handed-off", "fingerprint": None, "routeUuid": GUARD},
                        {"guardStatus": "rearming", "fingerprint": None}, {"extra": True}):
            with self.subTest(changes=changes), self.assertRaises(self.error):
                validate({**state, **changes}, GUARD)
        request = self.h["validate_session_start_payload"]
        self.assertEqual(request({"version": 1, "mode": "startup-guard"}, UID),
                         {"version": 1, "mode": "startup-guard"})
        for extra in ({"version": True}, {"uid": UID}, {"allowMark": 438}, {"exceptUid": UID}):
            with self.subTest(extra=extra), self.assertRaises(self.error):
                request({"version": 1, "mode": "startup-guard", **extra}, UID)


if __name__ == "__main__":
    unittest.main()
