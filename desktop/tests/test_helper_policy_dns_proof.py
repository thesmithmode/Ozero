import importlib.machinery
import importlib.util
import io
import json
from contextlib import ExitStack, nullcontext
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest import mock


path = Path(__file__).resolve().parents[1] / 'linux' / 'ozero-net-helper'
loader = importlib.machinery.SourceFileLoader('ozero_helper_dns_proof', str(path))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
DEVICE = '76f8388f-317b-447c-9a9c-145e14858478'
ROUTE = '65f8388f-317b-447c-9a9c-145e14858478'
CLASSIFIER = '54f8388f-317b-447c-9a9c-145e14858478'
PARENT = '43f8388f-317b-447c-9a9c-145e14858478'


class StaticSystemDnsProofTest(unittest.TestCase):
    def setUp(self):
        self.files = {
            helper.RESOLV_CONF: ['nameserver 192.168.1.1'],
            '/etc/nsswitch.conf': ['hosts: files dns'],
            '/etc/hosts': ['127.0.0.1 localhost'],
        }

    def config(self):
        with mock.patch.object(helper, 'read_resolver_config', side_effect=lambda path: self.files[path]), \
                mock.patch.object(helper.os.path, 'lexists', return_value=False):
            return helper.static_dns_proof_configuration()

    def test_only_known_nss_and_nonloopback_ipv4_servers_are_admitted(self):
        servers, digest, module = self.config()
        self.assertEqual(servers, ['192.168.1.1'])
        self.assertEqual(len(digest), 64)
        self.assertEqual(module, 'none')
        self.files['/etc/nsswitch.conf'] = ['hosts: files mdns4_minimal [NOTFOUND=return] dns']
        with mock.patch.object(helper, 'validate_root_directory'), \
                mock.patch.object(helper, 'validate_installed_file'), \
                mock.patch.object(helper, 'file_sha256', return_value='c' * 64):
            self.assertEqual(self.config()[2], 'c' * 64)
        self.files['/etc/nsswitch.conf'] = ['hosts: files dns']
        invalid = [
            (helper.RESOLV_CONF, ['nameserver 127.0.0.1']),
            (helper.RESOLV_CONF, ['nameserver ::1']),
            (helper.RESOLV_CONF, ['nameserver 169.254.1.1']),
            (helper.RESOLV_CONF, ['nameserver 192.168.1.1', 'nameserver 192.168.1.1']),
            (helper.RESOLV_CONF, ['nameserver 192.168.1.1', 'search local']),
            (helper.RESOLV_CONF, ['nameserver 192.168.1.1', 'options ndots:2']),
            ('/etc/nsswitch.conf', ['hosts: files mdns4_minimal [NOTFOUND=return] dns mdns4']),
            ('/etc/nsswitch.conf', ['hosts: files mdns4_minimal [UNAVAIL=return] dns']),
            ('/etc/nsswitch.conf', ['hosts: files dns', 'hosts: files dns']),
            ('/etc/hosts', ['127.0.0.1 ipapi.co']),
        ]
        for path, value in invalid:
            old = self.files[path]
            self.files[path] = value
            with self.subTest(path=path, value=value), self.assertRaises(helper.HelperError):
                self.config()
            self.files[path] = old

    def test_unknown_output_hooks_legacy_tables_and_foreign_tunnels_are_refused(self):
        route = {'plan': {'dnsServers': ['1.1.1.1']}}
        own = {'chain': {'family': 'inet', 'table': helper.NFT_DNS_TABLE, 'hook': 'output'}}
        links = [{'ifname': 'lo'}, {'ifname': 'eth0'},
                 {'ifname': helper.POLICY_TUN_INTERFACE, 'linkinfo': {'info_kind': 'tun'}}]
        def query(arguments):
            if arguments == ['-d', 'link', 'show']:
                return links
            device = helper.POLICY_TUN_INTERFACE if arguments[3] == '1.1.1.1' else 'eth0'
            return [{'dev': device}]
        nft = SimpleNamespace(returncode=0, stdout=json.dumps({'nftables': [own]}).encode())
        with mock.patch.object(helper, 'read_resolver_config', return_value=[]), \
                mock.patch.object(helper, 'run_nft', return_value=nft), \
                mock.patch.object(helper, 'query_ip_json', side_effect=query):
            helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'])
            nft.stdout = json.dumps({'nftables': [own, {'chain': {
                'family': 'ip', 'table': 'foreign', 'hook': 'output'}}]}).encode()
            with self.assertRaises(helper.HelperError):
                helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'])
            nft.stdout = json.dumps({'nftables': [own]}).encode()
            links.append({'ifname': 'ozero-fptn', 'linkinfo': {'info_kind': 'tun'}})
            helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'], ['ozero-fptn'])
            links.pop()
            links.append({'ifname': 'foreign0', 'linkinfo': {'info_kind': 'wireguard'}})
            with self.assertRaises(helper.HelperError):
                helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'])
            links.pop()
            with mock.patch.object(helper, 'read_resolver_config', return_value=['nat']):
                with self.assertRaises(helper.HelperError):
                    helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'])

    def test_classifier_auxiliary_inventory_is_rechecked_after_malformed_output(self):
        invalid = [({}, []), ([None], []), ([], {}), ([], [None])]
        for family in (4, 6):
            for routes, rules in invalid:
                with self.subTest(family=family, routes=routes, rules=rules), \
                        mock.patch.object(helper, 'query_ip_json', side_effect=[routes, rules, [], []]) as query:
                    with self.assertRaisesRegex(helper.HelperError, 'auxiliary network state could not be inspected'):
                        helper.classifier_auxiliary_state(family)
                    self.assertEqual(helper.classifier_auxiliary_state(family), ([], []))
                    self.assertEqual(query.call_count, 4)

    def test_dns_proof_retries_after_legacy_kernel_inventory_is_readable(self):
        route = {'plan': {'dnsServers': ['198.51.100.53']}}
        legacy_path = '/proc/net/ip_tables_names'
        other_table = '/proc/net/ip6_tables_names'
        missing = {legacy_path: False, other_table: False}
        readable = False

        def resolver(path):
            if path == legacy_path and not readable:
                raise helper.ResolverInspectionError('fixture kernel inventory not readable')
            return []

        def query(arguments):
            if arguments == ['-d', 'link', 'show']:
                return [{'ifname': 'eth0'}, {'ifname': helper.POLICY_TUN_INTERFACE}]
            device = helper.POLICY_TUN_INTERFACE if arguments[3] == '198.51.100.53' else 'eth0'
            return [{'dev': device}]

        nft = SimpleNamespace(returncode=0, stdout=b'{"nftables":[]}')
        with mock.patch.object(helper, 'read_resolver_config', side_effect=resolver), \
                mock.patch.object(helper.os.path, 'exists', side_effect=lambda path: not missing[path]), \
                mock.patch.object(helper, 'run_nft', return_value=nft) as ruleset, \
                mock.patch.object(helper, 'query_ip_json', side_effect=query) as inventory:
            with self.assertRaisesRegex(helper.HelperError, 'System DNS proof is unavailable'):
                helper.require_static_dns_packet_path(route, 1000, ['192.0.2.53'])
            ruleset.assert_not_called()
            inventory.assert_not_called()

            readable = True
            helper.require_static_dns_packet_path(route, 1000, ['192.0.2.53'])
            ruleset.assert_called_once()
            self.assertEqual(inventory.call_count, 3)

            # A host without the legacy inventory is also inspected through a fresh nftables snapshot.
            readable = False
            missing[legacy_path] = True
            helper.require_static_dns_packet_path(route, 1000, ['192.0.2.53'])
            self.assertEqual(ruleset.call_count, 2)
            self.assertEqual(inventory.call_count, 6)

    def test_dns_proof_rejects_partial_network_observation_until_fresh_inventory_arrives(self):
        route = {'plan': {'dnsServers': ['198.51.100.53']}}
        links = [{'ifname': 'eth0'}, {'ifname': helper.POLICY_TUN_INTERFACE}, {'ifname': 'owned-parent'}]
        healthy = [links, [{'dev': 'eth0'}], [{'dev': helper.POLICY_TUN_INTERFACE}]]
        broken_snapshots = (
            [{}, healthy[1], healthy[2]],
            [[{}], healthy[1], healthy[2]],
            [links[:-1], healthy[1], healthy[2]],
            [links, [], healthy[2]],
            [links, [None], healthy[2]],
            [links, [{}], healthy[2]],
            [links, [{'dev': 'eth0', 'type': 'blackhole'}], healthy[2]],
            [links, healthy[1], [{'dev': 'eth0'}]],
        )
        nft = SimpleNamespace(returncode=0, stdout=b'{"nftables":[]}')
        for broken in broken_snapshots:
            current = broken

            def query(arguments):
                if arguments == ['-d', 'link', 'show']:
                    return current[0]
                return current[1] if arguments[3] == '192.0.2.53' else current[2]

            with self.subTest(observation=broken), \
                    mock.patch.object(helper, 'read_resolver_config', return_value=[]), \
                    mock.patch.object(helper, 'run_nft', return_value=nft) as ruleset, \
                    mock.patch.object(helper, 'query_ip_json', side_effect=query):
                with self.assertRaisesRegex(helper.HelperError, 'System DNS proof is unavailable'):
                    helper.require_static_dns_packet_path(route, 1000, ['192.0.2.53'], ['owned-parent'])
                current = healthy
                helper.require_static_dns_packet_path(route, 1000, ['192.0.2.53'], ['owned-parent'])
                self.assertEqual(ruleset.call_count, 2)

    def test_device_owned_by_another_uid_is_not_a_dns_proof(self):
        state = {'uuid': DEVICE, 'mode': 'singbox-tun', 'phase': 'active', 'uid': 2000,
                 'interfaceName': helper.POLICY_TUN_INTERFACE}
        with mock.patch.object(helper, 'lease_files', return_value=[DEVICE]), \
                mock.patch.object(helper, 'read_state', return_value=state):
            with self.assertRaises(helper.HelperError):
                helper.find_active_singbox_tun_lease(1000, helper.POLICY_TUN_INTERFACE)

    def test_only_current_parent_interfaces_can_coexist_and_their_identity_is_captured(self):
        device = {'parentUuid': PARENT}
        state = {'linkIndex': 7, 'mode': 'fptn-tun'}
        with mock.patch.object(helper, 'bound_egress_parents', return_value=['ozero-fptn']), \
                mock.patch.object(helper, 'read_state', return_value=state), \
                mock.patch.object(helper, 'tunnel_link_index', return_value=7):
            ids, interfaces, fingerprint = helper.static_dns_parent_identity(device, 1000)
            self.assertEqual(ids, [PARENT])
            self.assertEqual(interfaces, ['ozero-fptn'])
            self.assertEqual(len(fingerprint), 64)
            state['linkIndex'] = 8
            with self.assertRaises(helper.HelperError):
                helper.static_dns_parent_identity(device, 1000)

    def test_dns_route_already_using_a_native_parent_is_not_accepted(self):
        route = {'plan': {'dnsServers': ['1.1.1.1']}}
        nft = SimpleNamespace(returncode=0, stdout=json.dumps({'nftables': []}).encode())
        links = [{'ifname': helper.POLICY_TUN_INTERFACE, 'linkinfo': {'info_kind': 'tun'}},
                 {'ifname': 'ozero-fptn', 'linkinfo': {'info_kind': 'tun'}}]
        with mock.patch.object(helper, 'read_resolver_config', return_value=[]), \
                mock.patch.object(helper, 'run_nft', return_value=nft), \
                mock.patch.object(helper, 'query_ip_json', side_effect=lambda args: (
                    links if args == ['-d', 'link', 'show'] else [{'dev': 'ozero-fptn'}]
                )):
            with self.assertRaises(helper.HelperError):
                helper.require_static_dns_packet_path(route, 1000, ['192.168.1.1'], ['ozero-fptn'])

    def test_broker_refuses_lost_guard_and_different_or_stopping_owner(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        device = {'uuid': DEVICE, 'classifierUuid': CLASSIFIER}
        route = {'uuid': ROUTE, 'dnsBackend': 'nftables', 'dnsGuardFingerprint': 'a' * 64,
                 'linkIndex': 15, 'plan': {'dnsServers': ['1.1.1.1']}}
        broker._leases = {DEVICE: helper.SessionBrokerLease({}, lambda: None),
                          ROUTE: helper.SessionBrokerLease({}, lambda: None),
                          CLASSIFIER: helper.SessionBrokerLease({'pid': 123}, lambda: None)}

        def guard(_owner, fingerprints):
            fingerprints.append('a' * 64)
            return 7

        patches = [mock.patch.object(helper, 'lease_lock', return_value=nullcontext()),
                   mock.patch.object(helper, 'find_active_singbox_tun_lease', return_value=device),
                   mock.patch.object(helper, 'find_policy_route_guard', return_value=route),
                   mock.patch.object(helper, 'ensure_singbox_tun_interface'),
                   mock.patch.object(helper, 'classifier_missing_addresses', return_value=set()),
                   mock.patch.object(helper, 'static_dns_parent_identity', return_value=([], [], 'd' * 64)),
                   mock.patch.object(helper, 'require_retained_dns_guard'),
                   mock.patch.object(helper, 'nft_dns_redirect_handle', side_effect=guard),
                   mock.patch.object(helper, 'static_dns_proof_configuration',
                                     return_value=(['192.168.1.1'], 'b' * 64, 'none')),
                   mock.patch.object(helper, 'require_static_dns_packet_path'),
                   mock.patch.object(helper, 'proc_start_ticks', return_value=42),
                   mock.patch.object(helper, 'verify_tunnel_process_privileges', return_value=True),
                   mock.patch.object(helper, 'tunnel_link_index', return_value=15)]
        with ExitStack() as stack:
            for patcher in patches:
                stack.enter_context(patcher)
            broker._policy_dns_worker('request', DEVICE)
            self.assertTrue(json.loads(output.getvalue().splitlines()[-1])['ok'])
            broker._policy_dns_worker('request', ROUTE)
            self.assertEqual(json.loads(output.getvalue().splitlines()[-1])['result'], {'status': 'unavailable'})
            broker._stopping.add(CLASSIFIER)
            broker._policy_dns_worker('request', DEVICE)
            self.assertEqual(json.loads(output.getvalue().splitlines()[-1])['result'], {'status': 'unavailable'})
            broker._stopping.clear()
            route['dnsGuardFingerprint'] = 'c' * 64
            broker._policy_dns_worker('request', DEVICE)
            self.assertEqual(json.loads(output.getvalue().splitlines()[-1])['result'], {'status': 'unavailable'})
            route['dnsGuardFingerprint'] = 'a' * 64
            with mock.patch.object(helper, 'static_dns_parent_identity',
                                   return_value=([PARENT], ['ozero-fptn'], 'e' * 64)):
                broker._policy_dns_worker('request', DEVICE)
                self.assertEqual(json.loads(output.getvalue().splitlines()[-1])['result'], {'status': 'unavailable'})
                broker._leases[PARENT] = helper.SessionBrokerLease({}, lambda: None)
                broker._policy_dns_worker('request', DEVICE)
                self.assertEqual(json.loads(output.getvalue().splitlines()[-1])['result']['parentFingerprint'], 'e' * 64)

    def test_broker_inspection_rejects_client_controlled_payload(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, 0, output, persistent_recovery=False)
        with mock.patch.object(broker, '_track_worker') as worker:
            self.assertTrue(broker._handle_request({
                'requestId': ROUTE, 'operation': 'inspect-policy-dns', 'leaseId': DEVICE,
                'payload': {'resolver': '192.0.2.1'},
            }))
            worker.assert_not_called()
            self.assertFalse(json.loads(output.getvalue())['ok'])


if __name__ == '__main__':
    unittest.main()
