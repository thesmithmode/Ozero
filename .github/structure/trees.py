"""Extract physical size and control-flow metrics from supported source files."""

from importlib import import_module
from pathlib import Path
import re
import warnings

from tree_sitter import Language, Parser


LANGUAGES = {
    '.java': ('tree_sitter_java', 'language'),
    '.kt': ('tree_sitter_kotlin', 'language'),
    '.kts': ('tree_sitter_kotlin', 'language'),
    '.go': ('tree_sitter_go', 'language'),
    '.ts': ('tree_sitter_typescript', 'language_typescript'),
    '.tsx': ('tree_sitter_typescript', 'language_tsx'),
    '.js': ('tree_sitter_javascript', 'language'),
    '.jsx': ('tree_sitter_javascript', 'language'),
    '.mjs': ('tree_sitter_javascript', 'language'),
    '.cjs': ('tree_sitter_javascript', 'language'),
    '.svelte': ('tree_sitter_svelte', 'language'),
}
CLASS_TYPES = {'class_declaration', 'class', 'object_declaration', 'interface_declaration',
               'enum_declaration', 'record_declaration'}
FUNCTION_TYPES = {'function_declaration', 'method_declaration', 'constructor_declaration',
                  'method_definition', 'generator_function_declaration', 'arrow_function',
                  'function_expression', 'generator_function'}
CONTROLS = {'if_statement', 'if_expression', 'for_statement', 'for_in_statement',
            'enhanced_for_statement', 'while_statement', 'do_statement',
            'do_while_statement', 'switch_statement', 'switch_expression',
            'when_expression', 'select_statement', 'try_statement', 'try_expression',
            'catch_clause', 'catch_block', 'ternary_expression'}
DECISIONS = {'if_statement', 'if_expression', 'for_statement', 'for_in_statement',
             'enhanced_for_statement', 'while_statement', 'do_statement',
             'do_while_statement', 'catch_clause', 'catch_block',
             'ternary_expression', 'conditional_expression', 'case_clause', 'switch_case',
             'expression_case', 'type_case', 'communication_case', 'when_entry',
             'switch_label'}
BINARY = {'binary_expression', 'binary_operator_expression', 'conjunction_expression',
          'disjunction_expression'}


def _parser(extension):
    module, factory = LANGUAGES[extension]
    return Parser(Language(getattr(import_module(module), factory)()))


def _text(node, data):
    return data[node.start_byte:node.end_byte].decode('utf-8', 'replace')


def _name(node, data):
    name = node.child_by_field_name('name')
    if name is None and node.type in {'class_declaration', 'object_declaration', 'function_declaration'}:
        name = next((child for child in node.named_children
                     if child.type in {'identifier', 'simple_identifier', 'type_identifier'}), None)
    if name is None and node.type in {'arrow_function', 'function_expression', 'generator_function'}:
        parent = node.parent
        if parent and parent.type in {'variable_declarator', 'pair', 'public_field_definition', 'field_definition'}:
            name = parent.child_by_field_name('name') or parent.child_by_field_name('key')
        if name is None:
            return '<callback>'
    return _text(name, data) if name else None


def _span(node):
    return node.end_point.row - node.start_point.row + 1


def _receiver(node, data):
    receiver = node.child_by_field_name('receiver')
    if receiver is None:
        return None
    stack = [receiver]
    while stack:
        current = stack.pop()
        if current.type == 'type_identifier':
            return _text(current, data)
        stack.extend(reversed(current.named_children))
    return None


def _flow(node, data):
    complexity = 1
    nesting = 0
    stack = [(child, 0) for child in node.named_children]
    while stack:
        current, depth = stack.pop()
        if current.type in FUNCTION_TYPES or current.type in CLASS_TYPES:
            continue
        if current.type in DECISIONS:
            if current.type not in {'switch_label', 'when_entry'} or not _text(current, data).lstrip().startswith(('default', 'else')):
                complexity += 1
        if current.type in BINARY:
            complexity += sum(1 for child in current.children if child.type in {'&&', '||', '??'})
        if current.type in CONTROLS:
            depth += 1
            nesting = max(nesting, depth)
        stack.extend((child, depth) for child in current.named_children)
    return {'function_lines': _span(node), 'complexity': complexity, 'nesting': nesting}


def _collect(root, data, offset=0):
    results = []
    classes = []

    stack = [(root, (), None)]
    while stack:
        node, scope, owner = stack.pop()
        kind = node.type
        name = _name(node, data)
        next_scope = scope
        next_owner = owner
        if kind in CLASS_TYPES and name:
            entry = [node, '.'.join((*scope, name)), 0]
            classes.append(entry)
            next_scope = (*scope, name)
            next_owner = entry
        elif kind in FUNCTION_TYPES and name:
            if owner is not None:
                owner[2] += 1
            receiver = _receiver(node, data)
            next_scope = (*scope, *((receiver,) if receiver else ()), name)
            results.append(('.'.join(next_scope), node.start_point.row + 1 + offset, _flow(node, data)))
            next_owner = None
        stack.extend((child, next_scope, next_owner) for child in reversed(node.named_children))
    results.extend((name, node.start_point.row + 1 + offset,
                    {'class_lines': _span(node), 'methods': methods})
                   for node, name, methods in classes)
    return sorted(results, key=lambda item: (item[1], item[0]))


def _parse(extension, data, path):
    root = _parser(extension).parse(data).root_node
    if root.has_error:
        warnings.warn(f'{path!r}: partial parse, some declarations may be missing', RuntimeWarning)
    if root.has_error and extension in {'.kt', '.kts'}:
        stack = [root]
        while stack:
            node = stack.pop()
            if node.type == 'ERROR' or node.is_missing:
                kind = 'MISSING' if node.is_missing else 'ERROR'
                row, column = node.start_point
                warnings.warn(f'{path!r}:{row + 1}:{column + 1}: {kind}', RuntimeWarning)
            stack.extend(reversed(node.children))
    return root


def measure(path: str, data: bytes):
    extension = Path(path).suffix.lower()
    if extension not in LANGUAGES:
        return
    root = _parse(extension, data, path)
    if extension != '.svelte':
        yield from _collect(root, data)
        return
    for node in root.named_children:
        if node.type != 'script_element':
            continue
        raw = next((child for child in node.named_children if child.type == 'raw_text'), None)
        if raw is None:
            continue
        tag = data[node.start_byte:raw.start_byte]
        is_ts = re.search(rb'\blang\s*=\s*["\']?(?:ts|typescript)\b', tag, re.I)
        script = data[raw.start_byte:raw.end_byte]
        script_root = _parse('.ts' if is_ts else '.js', script, path)
        yield from _collect(script_root, script, raw.start_point.row)
