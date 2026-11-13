#!/usr/bin/env python3
"""analyze_sim.py — FR-19 结果分析脚本（PRD-PROD v2.6）。

语言与依赖（FR-19 规则 1）：Python 3.10+；numpy 为项目钉版依赖（见 scripts/requirements.txt）。
为可移植性，numpy 缺失时自动回退到标准库 statistics，分析与口径不变。

用法：
    python scripts/analyze_sim.py runs/<run-dir>/output.json
    python scripts/analyze_sim.py runs/            # 批量分析目录

输出：
    - 控制台表格（疏散汇总 + §9 指标消费）
    - <run-dir>/analysis.json（可机读，含 output.json#/metrics 的 §9 指标）

特性（FR-19 AC-19-01~04）：
    - 示例输入产生预期输出；异常输入（文件缺失/JSON 损坏/结构非法）给出清晰错误并退出码 2；
    - 重复运行结果一致（纯函数，无随机源）；
    - 依赖版本记录于 scripts/requirements.txt；
    - 排除救援队（agentId 以 rescue- 开头），与 FR-15「不计入 agents.count」口径一致；
    - 直接消费 output.json#/metrics 的 §9 指标（evac_completion_time / congestion_density /
      reroute_count / facility_usage / rescue_arrival_time 等）。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

try:  # FR-19 规则 1：numpy 为钉版依赖；缺失时回退标准库
    import numpy as np
except ImportError:  # pragma: no cover - 仅在无 numpy 环境触发
    np = None

RESCUE_PREFIX = "rescue-"


def _aggregate(values):
    """对一组数值做 max/mean/median；numpy 优先，否则标准库（确定性，可复现）。"""
    if not values:
        return {"max": 0.0, "mean": 0.0, "median": 0.0}
    vals = [float(v) for v in values]
    if np is not None:
        arr = np.array(vals, dtype=float)
        return {
            "max": round(float(np.max(arr)), 1),
            "mean": round(float(np.mean(arr)), 1),
            "median": round(float(np.median(arr)), 1),
        }
    s = sorted(vals)
    n = len(s)
    median = s[n // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2.0
    return {"max": round(max(vals), 1), "mean": round(sum(vals) / n, 1), "median": round(median, 1)}


def analyze(output_path: Path) -> dict:
    # AC-19-02：异常输入给出清晰错误（不抛栈）
    if not output_path.exists():
        raise FileNotFoundError(f"output file not found: {output_path}")
    try:
        data = json.loads(output_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as e:
        raise ValueError(f"invalid JSON in {output_path}: {e}")
    if not isinstance(data, dict):
        raise ValueError("output.json root must be a JSON object")

    traj = data.get("trajectory") or []
    manifest = data.get("runManifest") or {}
    metrics = data.get("metrics") or {}

    if not traj:
        return {"error": "empty trajectory", "run": manifest.get("manifestId")}

    # 按 agent 分组；排除救援队（FR-15：rescue-* 不计入 agents.count）
    by_agent: dict[str, list[dict]] = {}
    for row in traj:
        aid = row.get("agentId", "")
        if aid.startswith(RESCUE_PREFIX):
            continue
        by_agent.setdefault(aid, []).append(row)

    for rows in by_agent.values():
        rows.sort(key=lambda r: r.get("time", 0.0))

    final_states: dict[str, str] = {}
    evac_times: dict[str, float] = {}
    max_exposures: dict[str, float] = {}
    for aid, rows in by_agent.items():
        final_states[aid] = rows[-1].get("state", "unknown")
        max_exposures[aid] = max((r.get("smokeExposure", 0.0) for r in rows), default=0.0)
        for r in rows:
            if r.get("state") == "evacuated":
                evac_times[aid] = r.get("time", 0.0)
                break

    total = len(by_agent)
    evacuated = sum(1 for s in final_states.values() if s == "evacuated")
    incapacitated = sum(1 for s in final_states.values() if s == "incapacitated")
    stuck = sum(1 for s in final_states.values() if s == "stuck")
    incomplete = total - evacuated - incapacitated - stuck

    evac_completion = max(evac_times.values()) if evac_times else None

    # 出口流率：每 10s 窗口统计新 evacuate 人数
    window = 10.0
    flow_by_window: dict[int, int] = {}
    for t in evac_times.values():
        bucket = int(t // window)
        flow_by_window[bucket] = flow_by_window.get(bucket, 0) + 1
    exit_flow = {f"{b * window:.0f}-{(b + 1) * window:.0f}s": c for b, c in sorted(flow_by_window.items())}

    smoke_exposure = _aggregate(list(max_exposures.values()))

    # §9 指标直接采用 output.json#/metrics（消费新指标，关闭原挂账）
    sec_metrics = {
        "evac_completion_time": metrics.get("evac_completion_time"),
        "exit_flow": exit_flow,
        "congestion_density": metrics.get("congestion_density"),
        "smoke_exposure": smoke_exposure,
        "reroute_count": metrics.get("reroute_count"),
        "facility_usage": metrics.get("facility_usage"),
        "rescue_arrival_time": metrics.get("rescue_arrival_time"),
        "incapacitated_count": metrics.get("incapacitated_count"),
        "stuck_agent_count": metrics.get("stuck_agent_count"),
        "avg_waiting_steps": metrics.get("avg_waiting_steps"),
        "incomplete": metrics.get("incomplete"),
        "exitCountInitial": manifest.get("exitCountInitial"),
        "exitCountFinal": manifest.get("exitCountFinal"),
    }

    return {
        "run": manifest.get("manifestId"),
        "finalTime": manifest.get("finalTime"),
        "status": manifest.get("simulationStatus"),
        "reason": manifest.get("terminationReason"),
        "totalAgents": total,
        "evacuated": evacuated,
        "incapacitated": incapacitated,
        "stuck": stuck,
        "incomplete": incomplete,
        "evacuationRate": round(evacuated / total, 3) if total else 0.0,
        "evacCompletionTime": evac_completion,
        "metrics_s9": sec_metrics,
    }


def print_report(m: dict) -> None:
    if "error" in m:
        print(f"  [skip] {m.get('run')}: {m['error']}")
        return
    print(f"\n=== {m['run']} ===")
    print(f"  status={m.get('status')} reason={m.get('reason')} finalTime={m.get('finalTime')}s")
    print(f"  agents={m['totalAgents']} evacuated={m['evacuated']} ({m['evacuationRate'] * 100:.0f}%)"
          f" incapacitated={m['incapacitated']} stuck={m['stuck']} incomplete={m['incomplete']}")
    if m.get("evacCompletionTime") is not None:
        print(f"  evacuation completion: {m['evacCompletionTime']:.1f}s")
    s9 = m.get("metrics_s9", {})
    if s9.get("rescue_arrival_time") is not None:
        print(f"  rescue_arrival_time: {s9['rescue_arrival_time']}s")
    if s9.get("facility_usage"):
        print(f"  facility_usage: {s9['facility_usage']}")
    if s9.get("reroute_count") is not None:
        print(f"  reroute_count: {s9['reroute_count']}")
    if s9.get("congestion_density"):
        print(f"  congestion_density: {s9['congestion_density']}")
    if s9.get("evac_completion_time") is not None:
        print(f"  §9 evac_completion_time: {s9['evac_completion_time']}")


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print(__doc__)
        return 1
    target = Path(argv[1])
    if target.is_dir():
        outputs = sorted(target.rglob("output.json"))
        if not outputs:
            print(f"[analyze_sim] error: no output.json found under {target}", file=sys.stderr)
            return 2
    else:
        outputs = [target]

    failures = 0
    for op in outputs:
        try:
            m = analyze(op)
        except (FileNotFoundError, ValueError, KeyError) as e:
            print(f"[analyze_sim] error: {e}", file=sys.stderr)
            failures += 1
            continue
        print_report(m)
        try:
            op.parent.joinpath("analysis.json").write_text(
                json.dumps(m, indent=2, ensure_ascii=False), encoding="utf-8")
        except OSError as e:
            print(f"[analyze_sim] warn: cannot write analysis.json: {e}", file=sys.stderr)
    print(f"\nAnalyzed {len(outputs)} run(s); {failures} failed.")
    return 2 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
