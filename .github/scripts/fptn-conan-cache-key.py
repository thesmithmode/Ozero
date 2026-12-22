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


def stage_fingerprint(source: str) -> str:
    tree = ast.parse(source)
    patches = [
        node for node in tree.body
        if isinstance(node, ast.FunctionDef) and node.name == "patch_local_time_source"
    ]
    builds = [node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "build"]
    names = [
        node for node in ast.walk(tree)
        if isinstance(node, ast.Name) and node.id == "patch_local_time_source"
    ]
    if len(patches) == 1 and len(builds) == 1 and len(names) == 1:
        patch = patches[0]
        if len(patch.body) == 3:
            calls = patch.body[1:]
            if all(
                isinstance(statement, ast.Expr)
                and isinstance(statement.value, ast.Call)
                and len(statement.value.args) == 3
                and all(
                    isinstance(arg, ast.Constant) and isinstance(arg.value, str)
                    for arg in statement.value.args[1:]
                )
                for statement in calls
            ):
                for call in calls:
                    call.value.args[1:] = [ast.Constant(value=""), ast.Constant(value="")]
                expected_call = ast.dump(ast.parse("patch_local_time_source(source)").body[0])
                matching_calls = [
                    node for node in ast.walk(builds[0])
                    if isinstance(node, ast.Expr) and ast.dump(node) == expected_call
                ]
                contexts = [node for node in builds[0].body if isinstance(node, ast.With)]
                is_direct_build_call = (
                    len(matching_calls) == 1
                    and any(matching_calls[0] in context.body for context in contexts)
                )
                if ast.dump(patch, include_attributes=False) == _TIME_PATCH_SHAPE and is_direct_build_call:
                    tree.body.remove(patch)
                    target = matching_calls[0]

                    class RemovePatchCall(ast.NodeTransformer):
                        def visit_Expr(self, node):
                            return None if node is target else self.generic_visit(node)

                    RemovePatchCall().visit(builds[0])
                else:
                    # Reject normalization unless the entire function and call match.
                    return hashlib.sha256(source.encode("utf-8")).hexdigest()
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
