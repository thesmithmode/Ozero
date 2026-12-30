import io
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import gate


class Limits(unittest.TestCase):
    def test_only_new_or_worsened_debt_fails(self):
        for metric, limit in gate.LIMITS.items():
            for old, new, reject in [(0, 0, False), (0, 1, True), (5, 5, False),
                                     (5, 1, False), (5, 6, True)]:
                before, after = limit + old, limit + new
                result = list(gate.regressions(
                    [('C', 1, {metric: before})], [('C', 9, {metric: after})]))
                expected = [('C', 9, metric, before, after, limit)] if reject else []
                self.assertEqual(result, expected)

    def test_improvement_cannot_offset_another_regression(self):
        before = [('C.a', 1, {'complexity': 19}), ('C.b', 8, {'complexity': 17})]
        after = [('C.a', 2, {'complexity': 10}), ('C.b', 10, {'complexity': 18})]
        self.assertEqual(list(gate.regressions(before, after)),
                         [('C.b', 10, 'complexity', 17, 18, 15)])

    def test_overload_reordering_and_growth(self):
        before = [('f', 1, {'function_lines': 100}), ('f', 101, {'function_lines': 90})]
        self.assertFalse(list(gate.regressions(before, before[::-1])))
        after = before + [('f', 191, {'function_lines': 81})]
        self.assertEqual(list(gate.regressions(before, after)),
                         [('f', 191, 'function_lines', 0, 81, 80)])

    def test_warnings_do_not_block_but_ci_rejects_growth(self):
        row = ('app.py', 'C', 3, 'methods', 85, 86, 30)
        with patch('builtins.print') as output:
            self.assertEqual(gate.report([row], enforce=False), 0)
            self.assertEqual(gate.report([row], enforce=True), 1)
            self.assertIn('85 -> 86', output.call_args_list[-1].args[0])


class GitComparison(unittest.TestCase):
    def setUp(self):
        roots = patch.object(gate, 'ROOTS', ())
        roots.start()
        self.addCleanup(roots.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)
        self.git('init', '-q', '-b', 'main')
        self.git('config', 'user.name', 'CI')
        self.git('config', 'user.email', 'ci@example.invalid')
        self.git('config', 'core.hooksPath', '/dev/null')
        self.path = Path('old name.py')
        self.path.write_text('def run():\n' + '    pass\n' * 81)
        self.git('add', '.')
        self.git('commit', '-qm', 'initial')
        self.base = self.git('rev-parse', 'HEAD')

    def git(self, *args):
        return subprocess.check_output(['git', *args], text=True).strip()

    def test_index_only_and_committed_comparison_even_after_rename(self):
        self.git('mv', str(self.path), 'new name.py')
        current = Path('new name.py')
        current.write_text(current.read_text() + '    pass\n')
        self.git('add', '.')
        current.write_text('def run(): pass\n')
        expected = [('new name.py', 'run', 1, 'function_lines', 82, 83, 80)]
        self.assertEqual(list(gate.compare(self.base, staged=True)), expected)
        self.git('commit', '-qm', 'rename')
        self.assertEqual(list(gate.compare(self.base)), expected)
        self.assertFalse(list(gate.compare('HEAD', staged=True)))

    def test_added_file_and_deletion(self):
        self.git('rm', '-q', str(self.path))
        self.assertFalse(list(gate.compare(self.base, staged=True)))
        Path('new.py').write_text('def added():\n' + '    pass\n' * 80)
        self.git('add', '.')
        self.assertEqual(list(gate.compare(self.base, staged=True)),
                         [('new.py', 'added', 1, 'function_lines', 0, 81, 80)])

    def test_empty_tree_report_is_advisory_and_ci_still_rejects_growth(self):
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'regression')
        empty_tree = subprocess.check_output(
            ['git', 'hash-object', '-t', 'tree', '--stdin'], input='', text=True).strip()
        with patch('sys.argv', ['gate.py', '--base', empty_tree]), \
             patch('sys.stdout', new_callable=io.StringIO) as output:
            self.assertEqual(gate.main(), 0)
            self.assertIn('WARNING old name.py:1: run: function_lines 0 -> 83', output.getvalue())
        event = Path('event.json')
        event.write_text(json.dumps({'before': self.base, 'ref': 'refs/heads/PC'}))
        with patch.dict(os.environ, {'GITHUB_EVENT_PATH': str(event)}), \
             patch('sys.argv', ['gate.py', '--ci']), \
             patch('sys.stdout', new_callable=io.StringIO) as output:
            self.assertEqual(gate.main(), 1)
            self.assertIn('function_lines 82 -> 83', output.getvalue())

    def test_event_bases(self):
        self.git('update-ref', 'refs/remotes/origin/main', self.base)
        self.git('commit', '--allow-empty', '-qm', 'new')
        self.assertEqual(gate.event_base({'before': self.base}), self.base)
        self.assertEqual(gate.event_base({'pull_request': {'base': {'sha': self.base}}}), self.base)
        event = {'before': '0' * 40, 'repository': {'default_branch': 'main'}}
        self.assertEqual(gate.event_base(event), self.base)

    def test_pc_push_checks_previous_push_and_accumulated_branch_changes(self):
        self.git('update-ref', 'refs/remotes/origin/PC', self.base)
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'regression')
        previous_push = self.git('rev-parse', 'HEAD')
        self.git('commit', '--allow-empty', '-qm', 'later push')
        event = {'before': previous_push, 'ref': 'refs/heads/pc/example'}
        bases = gate.ci_bases(event)
        self.assertEqual(bases, [previous_push, self.base])
        self.assertFalse(list(gate.compare(bases[0])))
        self.assertEqual(list(gate.compare(bases[1])),
                         [('old name.py', 'run', 1, 'function_lines', 82, 83, 80)])

    def test_pc_push_without_origin_pc_fails_closed(self):
        event = {'before': self.base, 'ref': 'refs/heads/pc/example'}
        with self.assertRaises(subprocess.CalledProcessError):
            gate.ci_bases(event)

    def test_new_pc_branches_compare_from_pc_fork_and_fail_closed(self):
        self.git('update-ref', 'refs/remotes/origin/main', self.base)
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'existing PC debt')
        pc = self.git('rev-parse', 'HEAD')
        self.git('update-ref', 'refs/remotes/origin/PC', pc)
        self.git('commit', '--allow-empty', '-qm', 'branch from PC')
        event = {'before': '0' * 40, 'ref': 'refs/heads/pc/example',
                 'repository': {'default_branch': 'main'}}
        self.assertEqual(gate.ci_bases(event), [pc])
        self.assertFalse(list(gate.compare(pc)))
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'new regression')
        self.assertEqual(list(gate.compare(gate.ci_bases(event)[0])),
                         [('old name.py', 'run', 1, 'function_lines', 83, 84, 80)])
        self.git('checkout', '-q', '-b', 'from-main', self.base)
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'regression from main')
        self.assertEqual(gate.ci_bases(event), [self.base])
        self.assertEqual(list(gate.compare(self.base)),
                         [('old name.py', 'run', 1, 'function_lines', 82, 83, 80)])
        self.git('update-ref', '-d', 'refs/remotes/origin/PC')
        with self.assertRaises(subprocess.CalledProcessError):
            gate.ci_bases(event)

    def test_new_pc_branch_from_diverged_main_rejects_main_regression(self):
        self.git('commit', '--allow-empty', '-qm', 'PC diverges')
        self.git('update-ref', 'refs/remotes/origin/PC', 'HEAD')
        self.git('checkout', '-q', '-b', 'diverged-main', self.base)
        self.path.write_text(self.path.read_text() + '    pass\n')
        self.git('commit', '-qam', 'regression on main')
        self.git('update-ref', 'refs/remotes/origin/main', 'HEAD')
        self.git('checkout', '-q', '-b', 'pc/from-main')
        event = {'before': '0' * 40, 'ref': 'refs/heads/pc/from-main',
                 'repository': {'default_branch': 'main'}}
        self.assertEqual(gate.ci_bases(event), [self.base])
        self.assertEqual(list(gate.compare(gate.ci_bases(event)[0])),
                         [('old name.py', 'run', 1, 'function_lines', 82, 83, 80)])

    def test_other_events_keep_their_original_base(self):
        for event in ({'before': self.base, 'ref': 'refs/heads/other'},
                      {'pull_request': {'base': {'sha': self.base}},
                       'ref': 'refs/heads/pc/example'}):
            self.assertEqual(gate.ci_bases(event), [self.base])
