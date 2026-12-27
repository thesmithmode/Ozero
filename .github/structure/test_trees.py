import unittest

from trees import measure


def metrics(path, source):
    return {name: (line, values) for name, line, values in measure(path, source.encode())}


class TreeMetricsTests(unittest.TestCase):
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
