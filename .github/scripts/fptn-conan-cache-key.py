#!/usr/bin/env python3
"""Conservative Conan key: ignore one checked patch of two fixed C++ files."""

import ast
import hashlib
import os
import sys
from pathlib import Path


_TIME_PATCH_SHAPE = ast.dump(ast.parse('''
def patch_local_time_source(source: Path) -> None:
    root = source / "src/fptn-protocol-lib/time"
    replace_once(root / "time_provider.h", "", "")
    replace_once(root / "time_provider.cpp", "", "")
''').body[0], include_attributes=False)
_TIME_PATCH_CALL = ast.dump(ast.parse("patch_local_time_source(source)").body[0])


def top_level_functions(tree: ast.Module, name: str) -> list[ast.FunctionDef]:
    return [
        node for node in tree.body
        if isinstance(node, ast.FunctionDef) and node.name == name
    ]


def normalize_time_patch_literals(patch: ast.FunctionDef) -> bool:
    if len(patch.body) != 3:
        return False
    calls = patch.body[1:]
    if not all(
        isinstance(statement, ast.Expr)
        and isinstance(statement.value, ast.Call)
        and len(statement.value.args) == 3
        and all(isinstance(arg, ast.Constant) and isinstance(arg.value, str) for arg in statement.value.args[1:])
        for statement in calls
    ):
        return False
    for call in calls:
        call.value.args[1:] = [ast.Constant(value=""), ast.Constant(value="")]
    return True


def remove_direct_build_patch_call(build: ast.FunctionDef) -> bool:
    for context in build.body:
        if not isinstance(context, ast.With):
            continue
        for statement in context.body:
            if isinstance(statement, ast.Expr) and ast.dump(statement) == _TIME_PATCH_CALL:
                context.body.remove(statement)
                return True
    return False


def stage_fingerprint(source: str) -> str:
    tree = ast.parse(source)
    patches = top_level_functions(tree, "patch_local_time_source")
    builds = top_level_functions(tree, "build")
    names = [
        node for node in ast.walk(tree)
        if isinstance(node, ast.Name) and node.id == "patch_local_time_source"
    ]
    if len(patches) == 1 and len(builds) == 1 and len(names) == 1 and normalize_time_patch_literals(patches[0]):
        patch = patches[0]
        if ast.dump(patch, include_attributes=False) != _TIME_PATCH_SHAPE or not remove_direct_build_patch_call(builds[0]):
            # Reject normalization unless the entire function and call match.
            return hashlib.sha256(source.encode("utf-8")).hexdigest()
        tree.body.remove(patch)
    return hashlib.sha256(ast.dump(tree, include_attributes=False).encode("utf-8")).hexdigest()


def main() -> None:
    if sys.argv[1:] == ["verify"]:
        sys.path.insert(0, "desktop/scripts/native/fptn")
        import stage

        archive = Path(".gradle/fptn-conan-dependency-cache/conan-cache.tgz")
        if not stage.verify_conan_cache_archive(archive):
            raise SystemExit("FPTN Conan archive integrity check failed")
        return
    source = Path("desktop/scripts/native/fptn/stage.py").read_text(encoding="utf-8")
    fingerprint = stage_fingerprint(source)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"fingerprint={fingerprint}\n")


if __name__ == "__main__":
    main()
