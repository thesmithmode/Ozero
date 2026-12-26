import runpy
import socket
from pathlib import Path
import unittest


smoke = runpy.run_path(str(Path(__file__).with_name('smoke_linux_deb_bye_https.py')))


def counter(name, packets):
    return {'counter': {'name': name, 'packets': packets, 'family': 'inet',
                        'table': 'ozero_bye_https_lab'}}


def tcp_row(remote='147100CB:01BB', state='01', inode='12345'):
    return f' 0: 010200C0:A012 {remote} {state} 00000000:00000000 00:0 0 1000 0 {inode} 1'


class ByeDpiHttpsLabTests(unittest.TestCase):
    def test_mark_rule_requires_exact_value_mask_table_and_no_inversion(self):
        parse = lambda value: int(str(value), 0) if value is not None else None
        helper = {'route_rule_priority': lambda rule: rule.get('priority'),
                  'MARK_PRIORITY': 10001, 'parse_rule_integer': parse}
        matches = smoke['marked_rule_matches']
        rule = {'priority': 10001, 'src': 'all', 'fwmark': '0x1b6', 'table': 254}
        self.assertTrue(matches(rule, helper, 438))
        for changes in ({'fwmask': '0xffff'}, {'fwmark': '0x1b7'}, {'table': 253}, {'not': True},
                        {'fwmark': '0x1b6/0xffff'}):
            with self.subTest(changes=changes):
                self.assertFalse(matches({**rule, **changes}, helper, 438))

    def test_only_expected_connection_owned_by_the_marked_process_counts(self):
        parse = smoke['peer_socket_owned']
        self.assertTrue(parse('header\n' + tcp_row(), {'12345'}))
        self.assertFalse(parse('header\n' + tcp_row(), {'99999'}))
        self.assertFalse(parse('header\n' + tcp_row(state='02'), {'12345'}))
        self.assertFalse(parse('header\n' + tcp_row(remote='147100CB:0050'), {'12345'}))
        self.assertFalse(parse('header\n' + tcp_row(remote='157100CB:01BB'), {'12345'}))
        mapped = '0000000000000000FFFF0000147100CB:01BB'
        self.assertTrue(parse('header\n' + tcp_row(remote=mapped), {'12345'}, socket.AF_INET6))
        for remote, state, owned in (
            (mapped, '01', {'99999'}),
            (mapped, '02', {'12345'}),
            (mapped.replace(':01BB', ':0050'), '01', {'12345'}),
            (mapped.replace('147100CB', '157100CB'), '01', {'12345'}),
            (mapped.replace('FFFF0000', '00000000'), '01', {'12345'}),
        ):
            with self.subTest(remote=remote, state=state, owned=owned):
                self.assertFalse(parse('header\n' + tcp_row(remote=remote, state=state), owned, socket.AF_INET6))
        self.assertFalse(parse('header\n' + tcp_row(remote=mapped), {'12345'}, socket.AF_INET))

    def test_firewall_requires_mark_and_retains_independent_unmarked_drop(self):
        rules = smoke['rules'](438)
        self.assertIn('oifname "lab0"', rules)
        self.assertIn('meta mark 438 counter name marked accept', rules)
        self.assertIn('counter name unmarked drop', rules)
        self.assertLess(rules.index('counter name marked accept'), rules.index('counter name unmarked drop'))

    def test_counters_reject_missing_duplicate_and_invalid_values(self):
        parse = smoke['parse_counters']
        self.assertEqual({'marked': 2, 'unmarked': 1},
                         parse({'nftables': [counter('marked', 2), counter('unmarked', 1)]}))
        for records in ([counter('marked', 2)],
                        [counter('marked', 2), counter('unmarked', 1), counter('marked', 4)],
                        [counter('marked', True), counter('unmarked', 1)],
                        [counter('marked', -1), counter('unmarked', 1)]):
            with self.subTest(records=records), self.assertRaises(RuntimeError):
                parse({'nftables': records})


if __name__ == '__main__':
    unittest.main()
