#!/usr/bin/env python3
"""Regenerate app/src/test/resources/merge_cases.txt from upstream OmniParser's merge function.

    python tools/make_merge_fixture.py path/to/OmniParser/util/utils.py
"""
import ast
import random
import sys
from pathlib import Path
from typing import List


def load_upstream(utils_py: str):
    tree = ast.parse(Path(utils_py).read_text(encoding="utf-8"))
    fn = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == "remove_overlap_new")
    scope = {"List": List}
    exec(compile(ast.Module(body=[fn], type_ignores=[]), utils_py, "exec"), scope)
    return scope["remove_overlap_new"]


def random_box(rng):
    x, y = rng.randrange(0, 300), rng.randrange(0, 300)
    return [x, y, x + rng.randrange(2, 120), y + rng.randrange(2, 90)]


def main() -> None:
    merge = load_upstream(sys.argv[1])
    rng = random.Random(7)
    lines = []
    for _ in range(200):
        icons = [{"type": "icon", "bbox": random_box(rng), "interactivity": True, "content": None}
                 for _ in range(rng.randrange(0, 14))]
        texts = [{"type": "text", "bbox": random_box(rng), "interactivity": False, "content": f"t{i}"}
                 for i in range(rng.randrange(0, 9))]
        lines += ["icon|%d|%d|%d|%d" % tuple(e["bbox"]) for e in icons]
        lines += ["text|%d|%d|%d|%d|%s" % (*e["bbox"], e["content"]) for e in texts]
        # Without OCR boxes upstream returns bare coordinates, so wrap them back into elements.
        out = [e if isinstance(e, dict) else {"type": "icon", "bbox": e, "content": None}
               for e in merge(icons, 0.7, texts)]
        out.sort(key=lambda e: e["content"] is None)
        lines += ["out|%d|%d|%d|%d|%s|%s" % (*e["bbox"], e["type"], (e["content"] or "").strip()) for e in out]
        lines.append("end")
    target = Path(__file__).resolve().parent.parent / "app/src/test/resources/merge_cases.txt"
    target.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()
