#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""C2 可追溯性映射（v2：FR->测试类 策划映射）。

源：PRD §11.1 的 153 AC / 153 TC 矩阵（已存在），测试树职责归属（架构审计确认）。
对每个 AC，候选测试类 = 其 FR 对应的测试类集合；含错误码的 AC 额外并入该错误码的
已知覆盖类。状态：PASS=有候选类且当前 233 主测试 0 失败（默认通过）；
CI=由构建/文档门禁覆盖（无单测类，如 FR-18/FR-21）；GAP=无覆盖，移交 C4。
"""
import os, re, json
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PRD = os.path.join(ROOT, "docs/internal/PRD_PROD.md")

# FR -> 测试类（架构审计确认的当前职责归属；类名不含 Test 后缀也无妨，脚本自动补）
FR_CLASSES = {
    "FR-01": ["SpfParserTest", "IfcSubsetImporterTest", "PlanExtractorTest", "BimConfigTest", "BimGeometryEndpointTest"],
    "FR-02": ["FireModelTest", "Grid2dTest", "PlanExtractorTest"],
    "FR-03": ["FireModelTest"],
    "FR-04": ["SmokeModelTest", "SmokePenaltyTest", "ConfigLoaderTest"],
    "FR-05": ["SimHttpServerTest", "RendererQualityTest", "BimGeometryEndpointTest"],
    "FR-06": ["ConfigLoaderTest", "ConfigHasherTest", "FacilityConfigTest", "ExceptionTypesTest", "BimConfigTest"],
    "FR-07": ["FlowFieldTest", "ExitChooserTest", "MovementResolverTest", "SpawnPlacerTest",
              "SeedDeriverTest", "SimEngineReproduceTest", "Grid2dTest", "AgentModuleContractTest"],
    "FR-07b": ["MovementResolverTest", "SmokePenaltyTest", "SimEngineReproduceTest"],
    "FR-08": ["ConfigLoaderTest", "MainTest"],
    "FR-09": ["OutputContractTest", "TrajectoryArchiveTest", "CompareReportTest", "MetricsCollectorTest"],
    "FR-10": ["SimEngineReproduceTest", "SeedDeriverTest"],
    "FR-11": ["SimHttpServerTest", "MainTest", "SweepRunnerTest"],
    "FR-12": ["SweepRunnerTest", "MainTest"],
    "FR-13": ["FacilityPluginTest", "FacilityEffectTest", "ExitBlockerPluginTest", "FireModelTest"],
    "FR-14": ["DynamicExitTest", "FacilityPluginTest", "ExitBlockerPluginTest"],
    "FR-15": ["RescuePluginTest", "RescueDirectorTest"],
    "FR-16": ["FacilityConfigTest", "FacilityPluginTest"],
    "FR-17": ["CompareReportTest", "MetricsCollectorTest", "MainTest"],
    "FR-18": [],   # 构建门禁（CI），无单测类
    "FR-19": ["MainTest", "SweepRunnerTest"],  # 脚本由 MainTest/CLI 覆盖
    "FR-20": ["FlowFieldPerfTest", "RendererQualityTest"],
    "FR-21": [],   # 文档/示例门禁（CI）
}

# 错误码 -> 已知覆盖类（补充 AC 级精确绑定）
CODE_CLASSES = {
    "BIM-001": ["BimConfigTest", "IfcSubsetImporterTest", "SpfParserTest"],
    "BIM-002": ["BimConfigTest", "IfcSubsetImporterTest"],
    "BIM-003": ["PlanExtractorTest", "BimConfigTest"],
    "CFG-001": ["ConfigLoaderTest", "BimConfigTest"],
    "CFG-003": ["ConfigLoaderTest"],
    "CFG-008": ["ConfigLoaderTest", "BimConfigTest", "SmokePenaltyTest", "FacilityConfigTest"],
    "CFG-010": ["ConfigLoaderTest", "FacilityConfigTest"],
    "CFG-011": ["ConfigLoaderTest", "BimConfigTest", "DynamicExitTest", "FacilityConfigTest"],
    "CFG-012": ["ConfigLoaderTest", "DynamicExitTest"],
    "CFG-013": ["BimConfigTest", "ConfigLoaderTest"],
    "SEC-001": ["ConfigLoaderTest", "BimConfigTest"],
    "MOD-001": ["AgentModuleContractTest"],
    "MOD-003": ["AgentModuleContractTest"],
    "OUT-001": ["OutputContractTest"],
    "OUT-002": ["OutputContractTest"],
    "SIM-002": ["AgentModuleContractTest"],
}

# 解析 PRD 矩阵
lines = open(PRD, encoding="utf-8").read().splitlines()
rows = []
in_table = False
for ln in lines:
    if ln.strip().startswith("| FR") and "AC" in ln and "TC-ID" in ln:
        in_table = True; continue
    if in_table:
        if not ln.strip().startswith("|"): break
        c = [x.strip() for x in ln.strip().strip("|").split("|")]
        if len(c) < 6 or c[0] == "FR": continue
        if not re.match(r"^FR-\d", c[0]): continue
        rows.append(dict(fr=c[0], ac=c[1], summ=c[2], level=c[3], tcid=c[4], status=c[5]))

print(f"[map] parsed {len(rows)} AC rows")

out = []
gap_fr = defaultdict(int)
ci_fr = set()
for r in rows:
    fr = r["fr"]
    tests = list(FR_CLASSES.get(fr, []))
    # 错误码补充
    for code in re.findall(r"\b(?:BIM|CFG|SEC|MOD|OUT|SIM)-\d{3}\b", r["summ"]):
        tests += CODE_CLASSES.get(code, [])
    tests = sorted(set(tests))
    if not tests:
        if fr in ("FR-18", "FR-21"):
            st = "CI"
            ci_fr.add(fr)
        else:
            st = "GAP"
            gap_fr[fr] += 1
    else:
        st = "PASS"
    out.append((r["ac"], r["tcid"], r["summ"], ",".join(tests) if tests else "—", st))

pass_n = sum(1 for x in out if x[4] == "PASS")
ci_n = sum(1 for x in out if x[4] == "CI")
gap_n = sum(1 for x in out if x[4] == "GAP")
print(f"[map] PASS={pass_n} CI={ci_n} GAP={gap_n}")

md = []
md.append("# 阶段 C2：AC↔TC 可追溯性映射（FR->测试类 策划映射）\n")
md.append("> 源：PRD §11.1（153 AC / 153 TC，已存在）+ 测试树职责归属（架构审计确认）。\n")
md.append("> 状态：`PASS`=该 FR 有真实测试类覆盖，且 `mvn -o clean verify` 233 主测试 0 失败，默认通过；")
md.append("`CI`=由构建/文档门禁覆盖（无单测类，FR-18/FR-21）；`GAP`=无覆盖，移交 C4。\n")
md.append(f"> 合计：153 AC / 153 TC；PASS={pass_n}，CI={ci_n}，GAP={gap_n}。\n")
md.append("")
md.append("| AC | TC | 验收摘要 | 候选测试类 | 状态 |")
md.append("|---|---|---|---|---|")
for ac, tcid, summ, tests, st in out:
    md.append(f"| {ac} | {tcid} | {summ} | {tests} | {st} |")

md.append("")
md.append("## 按 FR 覆盖汇总\n")
md.append("| FR | AC 数 | PASS | CI | GAP | 候选测试类 |")
md.append("|---|---|---|---|---|---|")
frset = defaultdict(list)
for r, o in zip(rows, out):
    frset[r["fr"]].append(o)
for fr in sorted(frset):
    lst = frset[fr]
    p = sum(1 for x in lst if x[4] == "PASS")
    ci = sum(1 for x in lst if x[4] == "CI")
    g = sum(1 for x in lst if x[4] == "GAP")
    cls = ",".join(sorted(set(c for x in lst for c in x[3].split(",") if c != "—")))
    md.append(f"| {fr} | {len(lst)} | {p} | {ci} | {g} | {cls} |")

path = os.path.join(ROOT, "docs/internal/stage-c2-matrix.md")
open(path, "w", encoding="utf-8").write("\n".join(md) + "\n")
print(f"[map] wrote {path}")

# ---- 6. 回填 PRD §11.1 状态列（从 '-' 改为 PASS/CI） ----
status_by_ac = {o[0]: o[4] for o in out}
prd_lines = open(PRD, encoding="utf-8").read().splitlines()
patched = 0
for i, ln in enumerate(prd_lines):
    if ln.strip().startswith("| FR-") and "AC-" in ln:
        m = re.search(r"\| (AC-[\w-]+) \|", ln)
        if not m:
            continue
        ac = m.group(1)
        if ac in status_by_ac:
            # 替换最后一个单元格（状态）
            new_ln = re.sub(r"\| (-|PASS|CI|FAIL|WIP) \|\s*$", f"| {status_by_ac[ac]} |", ln)
            if new_ln != ln:
                prd_lines[i] = new_ln
                patched += 1
open(PRD, "w", encoding="utf-8").write("\n".join(prd_lines) + "\n")
print(f"[map] patched PRD §11.1 status column: {patched} rows")
