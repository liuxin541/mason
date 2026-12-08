#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""schema <-> PRD 7.1 字段对账（B0 验收项，零差异才算通过）。

用法：
    python scripts/audit_fields.py
    python scripts/audit_fields.py --repo /path/to/mason

退出码：0 零差异；1 有差异；2 文件缺失/解析失败。
纯标准库，不依赖 jsonschema / pandas。
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

SCHEMA_REL = "docs/spec/scenario-config.schema.json"
PRD_REL = "docs/internal/PRD_PROD.md"


def schema_leaves(node, prefix="", out=None):
    """收集 schema 的叶子字段全限定名。"""
    if out is None:
        out = set()
    props = node.get("properties") if isinstance(node, dict) else None
    if not props:
        return out
    for name, sub in props.items():
        path = prefix + name
        if not isinstance(sub, dict):
            out.add(path)
            continue
        if sub.get("properties"):
            schema_leaves(sub, path + ".", out)
            continue
        items = sub.get("items")
        if isinstance(items, dict) and items.get("properties"):
            schema_leaves(items, path + "[].", out)
            continue
        out.add(path)
    return out


def prd_fields(text):
    """截取 PRD 7.1 表格，返回反引号包裹的字段名集合。"""
    start = text.find("### 7.1 ")
    if start < 0:
        raise ValueError("PRD 7.1 section not found")
    candidates = [p for p in (text.find("\n### ", start + 1), text.find("\n## ", start + 1)) if p >= 0]
    end = min(candidates) if candidates else len(text)
    section = text[start:end]
    fields = set()
    for line in section.splitlines():
        if not line.startswith("|"):
            continue
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if not cells:
            continue
        m = re.match(r"^`([^`]+)`$", cells[0])
        if m:
            fields.add(m.group(1))
    return fields


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo", default=None, help="repo root (default: parent of scripts/)")
    args = ap.parse_args()
    root = Path(args.repo).resolve() if args.repo else Path(__file__).resolve().parent.parent
    schema_path = root / SCHEMA_REL
    prd_path = root / PRD_REL
    for p in (schema_path, prd_path):
        if not p.is_file():
            print("[audit] missing file: %s" % p, file=sys.stderr)
            return 2
    try:
        schema = json.loads(schema_path.read_text(encoding="utf-8"))
        doc = prd_path.read_text(encoding="utf-8")
    except Exception as e:  # noqa: BLE001
        print("[audit] parse failed: %s" % e, file=sys.stderr)
        return 2

    leaves = schema_leaves(schema)
    table = prd_fields(doc)
    only_schema = sorted(leaves - table)
    only_prd = sorted(table - leaves)

    print("[audit] schema leaves = %d" % len(leaves))
    print("[audit] PRD 7.1 rows = %d" % len(table))
    print("[audit] only in schema (%d): %s" % (len(only_schema), only_schema))
    print("[audit] only in PRD    (%d): %s" % (len(only_prd), only_prd))
    if only_schema or only_prd:
        print("[audit] RESULT: FAIL (field diff)")
        return 1
    print("[audit] RESULT: PASS (%d/%d zero diff)" % (len(leaves), len(table)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
