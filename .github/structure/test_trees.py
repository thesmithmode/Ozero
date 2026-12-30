import unittest
import warnings
from types import SimpleNamespace
from unittest.mock import patch

from trees import _parse, measure


def metrics(path, source):
    return {name: (line, values) for name, line, values in measure(path, source.encode())}


class TreeMetricsTests(unittest.TestCase):
    def test_kotlin_parse_error_reports_error_and_missing_coordinates(self):
        error = SimpleNamespace(type='ERROR', is_missing=False, start_point=(2, 4), children=[])
        missing = SimpleNamespace(type=')', is_missing=True, start_point=(3, 5), children=[])
        root = SimpleNamespace(type='source_file', is_missing=False, has_error=True,
                               children=[error, missing])
        with patch('trees._parser') as parser, warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter('always')
            parser.return_value.parse.return_value.root_node = root
            _parse('.kt', b'fun broken(', 'broken.kt')
        parser.assert_called_once_with('.kt')
        messages = [str(item.message) for item in caught]
        self.assertEqual(messages, ["'broken.kt': partial parse, some declarations may be missing",
                                    "'broken.kt':3:5: ERROR", "'broken.kt':4:6: MISSING"])

    def test_other_languages_keep_only_previous_warning(self):
        root = SimpleNamespace(has_error=True)
        with patch('trees._parser') as parser, warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter('always')
            parser.return_value.parse.return_value.root_node = root
            _parse('.js', b'bad', 'component.svelte')
        parser.assert_called_once_with('.js')
        self.assertEqual([str(item.message) for item in caught],
                         ["'component.svelte': partial parse, some declarations may be missing"])

    def test_kotlin_parse_diagnostics_do_not_include_source(self):
        source = b'fun privateSentinel( {'
        with warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter('always')
            root = _parse('.kt', source, 'broken.kt')
        self.assertTrue(root.has_error)
        messages = [str(item.message) for item in caught]
        self.assertTrue(any('ERROR' in message or 'MISSING' in message for message in messages))
        self.assertNotIn('privateSentinel', '\n'.join(messages))

    def test_java_class_methods_and_controls(self):
        found = metrics('Example.java', '''class Example {
  private int run(boolean x) {
    if (x) {
      while (x) { return 1; }
    }
    return 0;
  }
  void empty() {}
}''')
        self.assertEqual(found['Example'], (1, {'class_lines': 9, 'methods': 2}))
        self.assertEqual(found['Example.run'], (2, {'function_lines': 6, 'complexity': 3, 'nesting': 2}))
        self.assertEqual(found['Example.empty'][1]['complexity'], 1)

    def test_kotlin_class_and_function(self):
        found = metrics('Example.kt', '''class Example {
    private fun run(x: Boolean): Int {
        if (x) return 1
        return 0
    }
}''')
        self.assertEqual(found['Example'], (1, {'class_lines': 6, 'methods': 1}))
        self.assertEqual(found['Example.run'], (2, {'function_lines': 4, 'complexity': 2, 'nesting': 1}))

    def test_go_methods_and_boolean_decisions(self):
        found = metrics('example.go', '''package example
func Run(a, b bool) bool {
    if a && b { return true }
    return false
}''')
        self.assertEqual(found['Run'], (2, {'function_lines': 4, 'complexity': 3, 'nesting': 1}))

    def test_go_receiver_qualifies_method(self):
        found = metrics('example.go', 'package example\ntype Item struct{}\nfunc (i *Item) Run() {}')
        self.assertIn('Item.Run', found)
