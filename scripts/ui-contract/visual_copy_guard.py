"""Detect substantial platform copies of shared Compose renderers."""
import re
from collections import Counter
from difflib import SequenceMatcher
from functools import lru_cache


TOKENS = re.compile(r'[A-Za-z_]\w*|\d+(?:\.\d+)?|[^\s]')
COMPOSABLE = re.compile(
    r'@Composable\s+(?:(?:private|internal|public|protected|inline)\s+)*'
    r'fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?\w+\s*\('
)


def balanced_end(source, start, opening, closing):
    depth = 1
    for index in range(start, len(source)):
        depth += (source[index] == opening) - (source[index] == closing)
        if not depth:
            return index + 1
    return None


@lru_cache(maxsize=None)
def composable_bodies(source):
    # The caller strips comments and literals while preserving offsets.
    result = []
    for match in COMPOSABLE.finditer(source):
        after_params = balanced_end(source, match.end(), '(', ')')
        if after_params is None:
            continue
        opening = source.find('{', after_params)
        if opening < 0 or re.search(r'=|;|\bfun\b|@Composable', source[after_params:opening]):
            continue
        end = balanced_end(source, opening + 1, '{', '}')
        if end is not None:
            result.append(tuple(TOKENS.findall(source[opening + 1:end - 1])))
    return tuple(result)


@lru_cache(maxsize=None)
def source_bodies(source):
    from test_shared_routes import clean
    return composable_bodies(clean(source))


def require_no_similar_copy(sources, symbol, owner):
    # Local import keeps this helper independent of the test module during discovery.
    from test_shared_routes import body

    expected = tuple(TOKENS.findall(body(sources[owner], symbol)))
    # Small functions are commonly adapters; exact copies remain covered separately.
    if len(expected) < 80:
        return
    counts = Counter(expected)
    for path, source in sources.items():
        skip_original = path == owner
        for candidate in source_bodies(source):
            if skip_original and candidate == expected:
                skip_original = False
                continue
            if not 0.94 * len(expected) <= len(candidate) <= len(expected) / 0.94:
                continue
            common = sum((counts & Counter(candidate)).values())
            if 2 * common / (len(expected) + len(candidate)) < 0.96:
                continue
            if SequenceMatcher(None, expected, candidate, autojunk=False).ratio() >= 0.96:
                raise AssertionError(f'{symbol}: near-duplicate renderer in {path}')
