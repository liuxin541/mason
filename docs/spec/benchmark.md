# 性能基准与内存预算

版本：v2.5-spec  
对应 PRD：内部版 §8、§11  
Owner：测试  
最后更新：2026-11-10  
冻结基线：PRD-PROD v2.9（2026-12-08 疏散语义解冻：FR-22 出口通行）；任何修改须升 spec 版本、同步 PRD 并重走 §12.1 双文档对账

## 1. 基准场景（Benchmark）

用于每次发布前的性能回归。相对**上一发布版本**运行时间退化 ≤10%。

| 参数 | 值 |
|---|---|
| Agent 数 | 500 |
| 网格 | 200 × 200 |
| 仿真时长 | 600 s |
| 步长 | 0.1 s（6000 步） |
| 出口数 | 5 |
| 烟气模型 | `simplified-v1` |
| 火焰 | 启用，1 个火源 |
| 设施 | 无 |
| 复现次数 | 5 次取中位数 |

**基准场景配置**：`benchmarks/bench-500a-200g-5e.json`（仓库内维护，与 schema 同步）。

## 2. 压力场景（Stress）

用于验证上限内不崩溃，不要求性能指标。

| 参数 | 值 |
|---|---|
| Agent 数 | 1000 |
| 网格 | 500 × 500 |
| 仿真时长 | 600 s |
| 步长 | 0.1 s |
| 出口数 | 20 |
| 烟气模型 | `simplified-v1` |
| 火焰 | 启用，3 个火源 |
| 设施 | 每出口 1 个消防栓 |

**压力场景配置**：`benchmarks/stress-1000a-500g-20e.json`。

## 3. 性能预算

| 指标 | 预算 | 场景 | 测量方式 |
|---|---|---|---|
| 流场重算单次 | ≤ 200 ms | 压力场景 | 线程 CPU 时间（判据）+ System.nanoTime（参考） |
| 仿真步进平均 | ≤ 5 ms/步 | 基准场景 | 总时长 / 步数 |
| 仿真步进 P99 | ≤ 15 ms/步 | 基准场景 | 分步计时 |
| 全场景完成时间 | ≤ 60 s | 基准场景 | 端到端 |
| 全场景完成时间 | ≤ 300 s | 压力场景 | 端到端 |

> 「流场重算单次 ≤ 200 ms」为 **L1 全量重算（含 `doseField[e]` 全场剂量表生成）** 的端到端口径，见 `agent-module.md` §4.6 约束 6。

> **判定口径（V1.3）**：判据取**当前线程 CPU 时间**（`ThreadMXBean.getCurrentThreadCpuTime`），墙钟时间仅作参考打印。原因：本负载为内存延迟受限（500×500×20，每场约 4 MB 工作集），开发机常年有 60%+ 的外部进程负载，墙钟会同时被 CPU 抢占与内存带宽竞争拉长——同一份代码 15 次取 min 在 202~236 ms 之间抖动，无法区分"机器忙"与"代码慢"。CPU 时间只累计本线程真正占用核心的时长，能稳定反映算法成本。`FlowFieldPerfTest` 同时输出 `cpuBest/cpuMedian/wallBest/wallMedian`，四者并列可用于判断退化来源。

## 4. 内存预算

| 项 | 单流场 | 说明 |
|---|---|---|
| cost 数组（float） | 200×200×4 = 160 KB | 基准场景 |
| direction 数组（short） | 200×200×2 = 80 KB | 基准场景 |
| doseField（float，每出口 1 张） | 200×200×4 = 160 KB | 基准场景，5 出口 = 0.8 MB；见 `agent-module.md` §4.6 |
| 快照时间戳（long） | 8 B | - |
| **单流场（基准）** | **≈ 400 KB**（含 doseField） | 5 出口 = 2.0 MB |
| **单流场（压力）** | 500×500×4×2 + 500×500×2 = 2.5 MB | 20 出口 = 50 MB（其中 doseField 20 MB） |

| 项 | 预算 |
|---|---|
| 流场总内存（含 doseField） | ≤ `simulation.flowfieldMemoryBudgetMB`（默认 100 MB），超限 CFG-012 |
| Agent 状态内存 | ≤ `simulation.agentMemoryBudgetMB`（默认 50 MB，PRD §6.2.11），估算超限 CFG-012 |
| 压力场景堆占用 | ≤ 3 GB |

`doseField[e][cell]` 在 L1 重算时全场预计算，复杂度 O(nx·ny·E)，与流场同量级；**不得**按 `(agentId, exitId)` 逐 Agent 回溯路径。

**内存布局约束**（代码审查）：

- 流场 cost 用 `float[]` 一维数组，索引 `iy * nx + ix`；
- direction 用 `short[]`，编码 0–7；
- 不用 `double`，不用对象数组，避免 GC；
- 多出口流场共享 `int[]` 索引映射。

## 5. JVM 参数

推荐参数（生产运行，写入 README）：

```
-Xms2g -Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=200
```

基准场景堆占用约 1.5 GB，压力场景约 2.5 GB。

**基准测量的 JVM 参数（与生产不同，写在 `mason/pom.xml` 的 `perf` profile 里）**：

```
-Xms512m -Xmx1g -XX:+UseSerialGC
```

理由：单次 L1 重算要分配约 50 MB 临时数组（cost 20 MB + dir 10 MB + dose 20 MB），15 次取样即约 750 MB 短命大对象。默认 G1 在「小堆 + 高分配率」下，并发回收线程会与计算线程抢内存带宽，同一份代码的 CPU 时间中位数在 187~234 ms 间漂移（见 §3 判定口径）；固定堆配 Serial GC 后回收变成同步拷贝、无并发线程竞争，cpuBest 稳定在 171 ms（连续三轮一致）。两者不可混用：生产用 G1 是因为堆到 2~4 GB，测量用 Serial 是因为堆只有 1 GB。

## 6. 退化基准线

- **性能**：相对上一发布版本，基准场景运行时间退化 ≤10%；
- **内存**：压力场景堆占用 ≤3 GB，超限视为回归；
- **测量工具**：JMH 用于微基准，端到端用 `System.nanoTime`；
- **环境**：CI 固定 runner 规格（2 vCPU / 8 GB 内存；运行时 `-Xmx4g` 需机器内存明显大于堆，4 GB 的 runner 放不下 4 GB 堆），避免环境漂移；无 CI 时须在测量记录中写明机器内存与当时可用内存——堆放不进物理内存会触发分页，CPU 时间也会被拉长，此时结论不成立；
- **记录**：每次基准结果写入 `benchmarks/results/YYYY-MM-DD.json`，包含 commit、JVM 参数、场景配置哈希。

## 7. AC ↔ Benchmark 映射

| AC | Benchmark 测量 |
|---|---|
| AC-07-07 | L1 流场重算（含 doseField 生成）≤ 200 ms |
| AC-07-43 | 压力场景堆占用 ≤ 3 GB |
| AC-07-44 | 流场数组类型（代码审查） |
| AC-20-01 | 高档位可视化可运行 |
| AC-20-02 | 大场景自动降档不崩溃 |
| 发布门禁 | 基准退化 ≤10%，压力场景不崩溃 |

## 8. 基准场景维护

- 基准配置变更需 PRD 变更并通知 owner；
- 每次发布前必须重跑基准与压力场景；
- 结果与上一版本对比，退化超阈值阻断发布；
- 基准结果归档至 `benchmarks/results/`，保留最近 10 个版本。

## 9. 参数标定量级备注（非门禁项，v2.5-r2）

`pathing.smokePenaltyWeight` 默认 `2.0`，PRD §6.2.10 的 `smokePenalty(cell)` 取值上界即 **2.0 cell**；而典型 `gridDistance` 为数十 cell。因此默认参数下，500~2000 ppm 区间烟气对 `flowCost` 的贡献 < 2 cell，远小于距离项。当前实际行为是**准阈值型**：

| 浓度区间 | 对寻路的效果 |
|---|---|
| ≤ `behavior.smokeAvoidThreshold`（500 ppm） | 无影响 |
| 500~2000 ppm | 弱梯度（≤ 2 cell 惩罚），通常不足以改变最短路径 |
| ≥ `behavior.smokeBlockThreshold`（2000 ppm） | `INFINITY` 完全阻断，强制绕行 |

**处置二选一（待 owner 拍板，M2 前）**：

1. **有意为之**：避烟主要靠 FR-07b 行为层 L2 与出口选择的 `S(e)` 归一化剂量项，流场只负责"全阻断"——则本备注即为设计说明，`smokePenaltyWeight` 保持 2.0 并标为「先验」；
2. **需要中浓度绕行**：重新标定 `smokePenaltyWeight`（按 `nx+ny` 量级缩放，或改为相对距离归一化），并在基准场景增加"中浓度烟气绕行率"观测项，同步 §1 基准配置与 §7 AC↔Benchmark 映射。

当前**不修改默认值**；`smokePenaltyWeight` 在 `scenario-config.schema.json` 与 `agent-module.md` 标为**待校准**。本节不作为发布门禁项，但 M2 前须给出结论并回填本节。
