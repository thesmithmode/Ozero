import unittest

from python_metrics import measure


class PythonMetricsTests(unittest.TestCase):
    def metrics(self, source):
        return {(name, line): values for name, line, values in measure('sample.py', source.encode())}

    def test_classes_methods_and_decorated_spans(self):
        result = self.metrics('''class Box:\n    @staticmethod\n    def _one():\n        pass\n\n    async def two(self):\n        return 2\n''')
        self.assertEqual(result[('Box', 1)], {'class_lines': 7, 'methods': 2})
        self.assertEqual(result[('Box._one', 3)], {'function_lines': 2, 'complexity': 1, 'nesting': 0})
        self.assertEqual(result[('Box.two', 6)], {'function_lines': 2, 'complexity': 1, 'nesting': 0})

    def test_nested_scopes_do_not_inflate_parent(self):
        result = self.metrics('''def outer(x):\n    def inner():\n        if x:\n            return 1\n    class Local:\n        def method(self):\n            while x:\n                break\n    return lambda: 1 if x else 0\n''')
        self.assertEqual(result[('outer', 1)], {'function_lines': 9, 'complexity': 1, 'nesting': 0})
        self.assertEqual(result[('outer.inner', 2)]['complexity'], 2)
        self.assertEqual(result[('outer.Local', 5)], {'class_lines': 4, 'methods': 1})
        self.assertEqual(result[('outer.Local.method', 6)]['nesting'], 1)

    def test_decisions_and_elif_nesting(self):
        result = self.metrics('''def choose(a, b, items):\n    if a and b:\n        for item in items:\n            if item:\n                return item\n    elif b or a:\n        return 1 if a else 0\n    return 0\n''')
        self.assertEqual(result[('choose', 1)], {'function_lines': 8, 'complexity': 8, 'nesting': 3})

    def test_comprehensions_and_exception_handlers(self):
        result = self.metrics('''async def collect(xs):\n    try:\n        return [x for x in xs if x for y in xs if y]\n    except ValueError:\n        return []\n    except TypeError:\n        return []\n''')
        self.assertEqual(result[('collect', 1)], {'function_lines': 7, 'complexity': 7, 'nesting': 3})

    def test_match_wildcard_and_nested_class_method_count(self):
        result = self.metrics('''class Outer:\n    class Inner:\n        def hidden(self):\n            pass\n    def choose(self, value):\n        match value:\n            case 1:\n                return 1\n            case _:\n                return 0\n''')
        self.assertEqual(result[('Outer', 1)]['methods'], 1)
        self.assertEqual(result[('Outer.Inner', 2)]['methods'], 1)
        self.assertEqual(result[('Outer.choose', 5)], {'function_lines': 6, 'complexity': 2, 'nesting': 1})

    def test_duplicate_names_remain_distinct(self):
        result = list(measure('sample.py', b'def f(): pass\ndef f(): pass\n'))
        self.assertEqual([(name, line) for name, line, _ in result], [('f', 1), ('f', 2)])


if __name__ == '__main__':
    unittest.main()
