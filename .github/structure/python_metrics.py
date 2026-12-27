"""Measure Python declarations using only the standard library.

Spans start at the declaration keyword and include the final physical line.
Complexity counts branching constructs, boolean operators, comprehension
clauses, exception handlers, and non-catch-all match cases. Nesting counts
control-flow constructs, with elif kept at the same level as its if.
Nested declarations and lambdas do not contribute to their enclosing function.
"""

import ast


_FUNCTIONS = (ast.FunctionDef, ast.AsyncFunctionDef)


class _FunctionMetrics(ast.NodeVisitor):
    def __init__(self):
        self.complexity = 1
        self.depth = 0
        self.nesting = 0

    def _inside(self, nodes):
        self.depth += 1
        self.nesting = max(self.nesting, self.depth)
        for node in nodes:
            self.visit(node)
        self.depth -= 1

    def visit_FunctionDef(self, node):
        pass

    visit_AsyncFunctionDef = visit_FunctionDef
    visit_ClassDef = visit_FunctionDef
    visit_Lambda = visit_FunctionDef

    def visit_If(self, node):
        self.complexity += 1
        self.visit(node.test)
        self._inside(node.body)
        if len(node.orelse) == 1 and isinstance(node.orelse[0], ast.If):
            self.visit(node.orelse[0])
        elif node.orelse:
            self._inside(node.orelse)

    def _loop(self, node):
        self.complexity += 1
        if isinstance(node, ast.While):
            self.visit(node.test)
        else:
            self.visit(node.iter)
        self._inside(node.body)
        if node.orelse:
            self._inside(node.orelse)

    visit_For = _loop
    visit_AsyncFor = _loop
    visit_While = _loop

    def visit_BoolOp(self, node):
        self.complexity += len(node.values) - 1
        self.generic_visit(node)

    def visit_IfExp(self, node):
        self.complexity += 1
        self.visit(node.test)
        self._inside([node.body, node.orelse])

    def _try(self, node):
        self.complexity += len(node.handlers)
        self._inside(node.body)
        for handler in node.handlers:
            if handler.type:
                self.visit(handler.type)
            self._inside(handler.body)
        if node.orelse:
            self._inside(node.orelse)
        if node.finalbody:
            self._inside(node.finalbody)

    visit_Try = _try
    visit_TryStar = _try

    def _with(self, node):
        for item in node.items:
            self.visit(item.context_expr)
        self._inside(node.body)

    visit_With = _with
    visit_AsyncWith = _with

    def visit_Match(self, node):
        self.visit(node.subject)
        for case in node.cases:
            catch_all = isinstance(case.pattern, ast.MatchAs) and case.pattern.pattern is None
            self.complexity += int(not catch_all or case.guard is not None)
            if case.guard:
                self.visit(case.guard)
            self._inside(case.body)

    def _comprehension(self, node):
        self.complexity += sum(1 + len(gen.ifs) for gen in node.generators)
        original_depth = self.depth
        for gen in node.generators:
            self.visit(gen.iter)
            self.depth += 1
            self.nesting = max(self.nesting, self.depth)
            for condition in gen.ifs:
                self.visit(condition)
        if isinstance(node, ast.DictComp):
            self.visit(node.key)
            self.visit(node.value)
        else:
            self.visit(node.elt)
        self.depth = original_depth

    visit_ListComp = _comprehension
    visit_SetComp = _comprehension
    visit_DictComp = _comprehension
    visit_GeneratorExp = _comprehension


class _Declarations(ast.NodeVisitor):
    def __init__(self):
        self.parts = []
        self.results = []

    def _name(self, node):
        return '.'.join([*self.parts, node.name])

    def _visit_body(self, node):
        self.parts.append(node.name)
        for child in node.body:
            self.visit(child)
        self.parts.pop()

    def visit_ClassDef(self, node):
        methods = sum(isinstance(child, _FUNCTIONS) for child in node.body)
        values = {'class_lines': node.end_lineno - node.lineno + 1, 'methods': methods}
        self.results.append((self._name(node), node.lineno, values))
        self._visit_body(node)

    def visit_FunctionDef(self, node):
        visitor = _FunctionMetrics()
        for child in node.body:
            visitor.visit(child)
        values = {'function_lines': node.end_lineno - node.lineno + 1,
                  'complexity': visitor.complexity, 'nesting': visitor.nesting}
        self.results.append((self._name(node), node.lineno, values))
        self._visit_body(node)

    visit_AsyncFunctionDef = visit_FunctionDef


def measure(path: str, data: bytes):
    """Yield qualified names, declaration lines, and metrics for Python code."""
    tree = ast.parse(data, filename=path)
    visitor = _Declarations()
    visitor.visit(tree)
    yield from visitor.results
