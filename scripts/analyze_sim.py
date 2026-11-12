#!/usr/bin/env python3
"""analyze_sim.py — V0.3a FR-19：从 output.json 聚合疏散关键指标。

用法：
    python scripts/analyze_sim.py runs/<run-dir>/output.json
    python scripts/analyze_sim.py runs/  # 批量分析

输出：
    - 控制台表格
    - <run-dir>/analysis.json（可机读）
"""
from __future__ import annotations

import json
import sys
from collections import defaultdict
from pathlib import Path
from statistics import mean, median


def analyze(output_path: Path) -> dict:
    data = json.loads(output_path.read_text(encoding="utf-8"))
    traj = data.get("trajectory", [])
    manifest = data.get("runManifest", {})

    if not traj:
        return {"error": "empty trajectory", "run": manifest.get("manifestId")}

    # 按 agent 分组
    by_agent: dict[str, list[dict]] = defaultdict(list)
    for row in traj:
        by_agent[row["agentId"]].append(row)

    # 按时间排序
    for rows in by_agent.values():
        rows.sort(key=lambda r: r["time"])

    # 每个 agent 的最终状态、疏散时间、最大暴露
    final_states: dict[str, str] = {}
    evac_times: dict[str, float] = {}
    max_exposures: dict[str, float] = {}
    for aid, rows in by_agent.items():
        final_states[aid] = rows[-1]["state"]
        max_exposures[aid] = max(r["smokeExposure"] for r in rows)
        for r in rows:
            if r["state"] == "evacuated":
                evac_times[aid] = r["time"]
                break

    total = len(by_agent)
    evacuated = sum(1 for s in final_states.values() if s == "evacuated")
    incapacitated = sum(1 for s in final_states.values() if s == "incapacitated")
    stuck = sum(1 for s in final_states.values() if s == "stuck")
    incomplete = total - evacuated - incapacitated - stuck

    # 最后一个疏散时间
    evac_completion = max(evac_times.values()) if evac_times else None

    # 出口流率：每 10 秒窗口统计新 evacuate 的人数
    window = 10.0
    flow_by_window: dict[int, int] = defaultdict(int)
    for t in evac_times.values():
        bucket = int(t // window)
        flow_by_window[bucket] += 1
    exit_flow = {f"{b*window:.0f}-{(b+1)*window:.0f}s": c for b, c in sorted(flow_by_window.items())}

    # 暴露分布
    exposures = list(max_exposures.values())

    metrics = {
        "run": manifest.get("manifestId"),
        "finalTime": manifest.get("finalTime"),
        "totalAgents": total,
        "evacuated": evacuated,
        "incapacitated": incapacitated,
        "stuck": stuck,
        "incomplete": incomplete,
        "evacuationRate": round(evacuated / total, 3) if total else 0,
        "evacCompletionTime": evac_completion,
        "exitFlow10s": exit_flow,
        "smokeExposure": {
            "max": round(max(exposures), 1) if exposures else 0,
            "mean": round(mean(exposures), 1) if exposures else 0,
            "median": round(median(exposures), 1) if exposures else 0,
        },
    }
    return metrics


def print_report(m: dict) -> None:
    if "error" in m:
        print(f"  [skip] {m['run']}: {m['error']}")
        return
    print(f"\n=== {m['run']} ===")
    print(f"  finalTime={m['finalTime']}s  agents={m['totalAgents']}")
    print(f"  evacuated={m['evacuated']} ({m['evacuationRate']*100:.0f}%)  "
          f"incapacitated={m['incapacitated']}  stuck={m['stuck']}  "
          f"incomplete={m['incomplete']}")
    if m["evacCompletionTime"] is not None:
        print(f"  evacuation completion: {m['evacCompletionTime']:.1f}s")
    print(f"  exit flow (per {10}s): {m['exitFlow10s']}")
    se = m["smokeExposure"]
    print(f"  smoke exposure (ppm·cell): max={se['max']}  mean={se['mean']}  median={se['median']}")


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print(__doc__)
        return 1
    target = Path(argv[1])
    outputs: list[Path]
    if target.is_dir():
        outputs = sorted(target.rglob("output.json"))
    else:
        outputs = [target]

    results = []
    for op in outputs:
        m = analyze(op)
        print_report(m)
        results.append(m)
        # 写 sidecar
        op.parent.joinpath("analysis.json").write_text(
            json.dumps(m, indent=2, ensure_ascii=False), encoding="utf-8"
        )
    print(f"\nAnalyzed {len(outputs)} run(s).")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
