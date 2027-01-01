#!/usr/bin/env python3
"""Statically validate patch helper call arity before editing a third-party checkout."""
import ast
from pathlib import Path
import sys

if len(sys.argv) != 2:
    raise SystemExit("usage: check-patch-script-arity.py <patch-script.py>")

path = Path(sys.argv[1])
try:
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
except (OSError, SyntaxError) as error:
    raise SystemExit(f"Cannot parse patch script: {error}") from error

expected_args = {
    "replace_once": 3,
    "replace_if_present_once": 3,
    "replace_function": 3,
    "write_once": 2,
}
errors = []
for node in ast.walk(tree):
    if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Name):
        continue
    expected = expected_args.get(node.func.id)
    if expected is None:
        continue
    actual = len(node.args)
    if actual != expected or node.keywords:
        line = getattr(node, "lineno", 0)
        errors.append(
            f"{path}:{line}: {node.func.id} expects {expected} positional "
            f"arguments and no keywords; found {actual} positional arguments "
            f"and {len(node.keywords)} keywords"
        )

if errors:
    print("\n".join(errors), file=sys.stderr)
    raise SystemExit(1)

print(f"Patch helper call arity OK: {path}")
