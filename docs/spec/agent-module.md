# AgentModule 接口与行为参数

版本：v2.5-spec（r3）  
对应 PRD：内部版 §6.2、FR-07b、FR-15  
Owner：智能体模块负责人  
最后更新：2026-11-10  
r2 变更：incapacitated 占位语义、耦合双阈值命名空间、§4.6 出口选择代价归一化口径  
r3 变更：删除与 PRD 冲突/无机制的 4 个行为参数；避烟判定每步执行；`dt_cell` 条件式；§4.6 缓存粒度改为 `(exitId, cell)` + `doseField` 全场预计算  
r4 变更（2026-12-09，纯增量，不改既有字段语义）：§1 补两个 `default` 方法 `exitFlowActive()` / `moduleInfo()`；新增 §4.7 协同模块（`coordinated`）运行期参数表与 Web 注入口径
r5 变更（2026-12-09）：§1 再补 `consumesGuidance()`；新增 §4.8 指挥广播（`/guidance`、`SimContext.guidance*`、`interventions.jsonl` 旁路落盘）与三条实现护栏；`coordinated` 升 0.5.0（场景 `moduleVersion` 同步）
r6 变更（2026-12-09）：新增 §4.9 出口封堵（`/blockExit`、`SimContext.pendingExitChange`、内核统一收口）与四条护栏；给出"封堵代价由容量而非选择决定"的实测口径。不改任何既有字段语义
r7 变更（2026-12-09）：§1 新增只读扩展点 `knowledgeLevel(agentId)`；新增 §4.10 知识状态着色（`personKnowledge[]` 旁路数组 + `knowledge` 覆盖率），`persons[]` 形状不变
冻结基线：PRD-PROD v2.9（2026-12-08 疏散语义解冻：FR-22 出口通行）；任何修改须升 spec 版本、同步 PRD 并重走 §12.1 双文档对账

## 1. 接口签名

```java
public interface AgentModule {
  String id();
  String version();

  void init(AgentModuleConfig cfg, SimContext ctx)
      throws ConfigException, SimException;

  void step(SimContext ctx, double dt) throws SimException;

  AgentOutput collectOutput();

  void shutdown();
}
```

### 契约约束

1. `id()` / `version()` 必须稳定，写入 RunManifest；
2. `init` 失败：`ConfigException`（CFG-001/CFG-008）或 `SimException`（SIM-002）；
3. `step` 失败：`SimException`（SIM-002），仿真内核隔离，不崩溃；
4. `collectOutput` 返回的 `AgentOutput` 必须通过 `output-spec.schema.json` 校验（OUT-001）；
5. **位置输出必须是整数 cell 坐标**，非整数返回 MOD-003。

两个带默认实现的扩展方法（模块可不覆写，默认不改变 V1.0 行为）：

```java
default boolean exitFlowActive() { return false; }          // true = 该模块走 V1.1 flow-rate 出口通行
default Map<String,Object> moduleInfo() { return Collections.emptyMap(); }  // 供 /components 面板展示
```

`moduleInfo()` 返回的键值必须是**只读快照**，不得含可变集合引用；键名不在本 spec 冻结范围内（面板展示用），但一旦在 PRD §7.2 或本文件登记即视为对外契约。

## 2. 行为状态机

```
             +----------+
   init ---> |  moving  | <-----------+
             +----+-----+             |
                  |                   |
        +---------+---------+         |
        |                   |         |
        v                   v         |
  +----------+        +----------+    |
  | waiting  |        |  stuck   |----+ 恢复移动
  +----+-----+        +----------+    |
       |                              |
       | 累计暴露达阈值               |
       v                              |
  +---------------+                   |
  | incapacitated |                   |
  +---------------+                   |

  到达出口 cell -> evacuated（终态）
```

### 转移条件

| 从 | 到 | 条件 |
|---|---|---|
| moving | waiting | 目标 cell 不可通行/容量满/烟气超阈值且无绕行方向 |
| waiting | moving | 下一步目标 cell 可通行且容量未满 |
| waiting | stuck | `stuckCounter >= behavior.stuckTimeout` |
| stuck | moving | 成功移动一步（`stuckCounter` 清零） |
| any | evacuated | 移动到出口 cell（`cellType == exit`） |
| any | incapacitated | `smokeExposure >= behavior.incapacitationSmokeDose` |

**stuck 是可恢复状态**，只记一次事件 `agent_stuck`；恢复移动后不再重复。

**incapacitated 行为**：

- 停止移动，累加器冻结；
- 占用 cell，**计入 `cellCapacity` 占位、其他 Agent 不可进入**；但**不计入 `congestion_density` 分子**（避免把静态失能者当拥堵源）；
- 不计入 `evacuated`，计入 `incapacitated_count`；
- `behavior.removeIncapacitated=true` 时从仿真移除（轨迹保留），默认 `false`；
- 仍参与烟气暴露计算，不再转状态。

## 3. 移动累加器（整数毫 cell）

每个 Agent 维护 `moveAccumulatorMilli`（int，单位 0.001 cell），初始 0。

```text
effectiveSpeedMilli = roundHalfEven(baseSpeed * 1000 * (1 - smokeSpeedPenalty * smokeRatio))
smokeRatio = min(1.0, currentSmoke / behavior.smokeAvoidThreshold)
moveAccumulatorMilli += roundHalfEven(effectiveSpeedMilli * dt)

while moveAccumulatorMilli >= 1000 且 已移动 cell 数 < maxCellsPerStep:
    沿流场方向移动 1 cell（若失败，不扣累加器，退出循环）
    moveAccumulatorMilli -= 1000
```

### 约束

1. **整数运算**，禁止浮点累加；
2. **舍入策略 `half-even`**（`Math.rint` 语义，伪代码统一写 `roundHalfEven`，**不是** `Math.round`），跨 JVM 一致；
3. **移动失败不扣累加器**；
4. **单步移动上限 `maxCellsPerStep`**（默认 2），超出截断并记警告；
5. 参数裸名与全限定名的映射见 §4.1（均位于 `behavior` 对象下）。

### 3.1 出口通行（V1.1 / FR-22）

出口吞吐有两种语义，由运行参数选择，**默认 V1.1 语义**：

| 语义 | 触发 | 出口服务方式 | 撤离上限 |
|---|---|---|---|
| `flow-rate`（默认） | 无参数 | 每出口 token 按 `rate = specificFlow × width` 补充（`dt` 步长、上限 1.0），进入出口 cell 消耗 1 token 后**通过即离开、不占用 cell** | 由服务率与步行时间决定 |
| `capacity-gated`（V1.0 回退） | `-Dmason.exitflow.enabled=false` | 出口 cell 按 `cellCapacity` 占用，终态 Agent 不释放 | **出口 cell 数 × 单 cell 容量** |

- `width` 取 `exits[].width`（米）；`specificFlow` 默认 1.3 人/(m·s)，可用 `-Dmason.exitflow.specificFlow` 覆盖（≤0 退回默认）。
- token 上限 1.0，**不允许跨步攒批**；出口集合变化（FR-14 动态出口）时宽度表重建、token 归零。
- 实际生效语义写入 `RunManifest.exitFlow`（`model=flow-rate|capacity-gated`）；字段缺失等同 `capacity-gated`。
- 两种语义的撤离人数/完成时间**不可混表比较**。

## 4. 行为参数表

所有参数进 ScenarioConfig，不允许硬编码。**校准状态**列：

- **先验**：有工程依据的默认值，可直接用；
- **待校准**：缺乏真实数据，默认值仅用于跑通，**发布时必须标注可调并按场景校准**。

### 4.1 避烟与出口选择

本表参数全部位于 ScenarioConfig 的 `behavior` 对象下（全限定名 `behavior.<参数>`）；正文与 PRD §6.2.x 使用裸名。耦合双阈值 `smokeAvoidThreshold` / `smokeBlockThreshold` **同属 `behavior` 命名空间**，启动校验强制前者小于后者（CFG-008）。

| 参数 | 类型 | 单位 | 默认 | 范围 | 校准状态 |
|---|---|---|---|---|---|
| `smokeAvoidThreshold` | number | ppm | 500 | 100..5000 | 待校准 |
| `smokeBlockThreshold` | number | ppm | 2000 | 500..10000 | 待校准 |
| `rerouteCooldown` | int | 步 | 20 | 5..100 | 先验 |

**避烟判定每步执行**（PRD §6.2.2 L2，响应延迟 ≤ 1 步，AC-07b-01）：移动前直接读目标 cell 浓度，**不设评估间隔参数**。v2.5-r3 按 §1.1「冲突以 PRD 为准并回改 spec」删除 `smokeEvalInterval`（原默认 10 步，会使 AC-07b-01 必然失败）。

**出口重选**只由 PRD FR-07 规则 7 的四项触发条件驱动；v2.5-r3 删除 `exitReselectThreshold`（原 0.2 相当于新增第 5 个触发条件，与规则 7 冲突）。

### 4.2 从众

| 参数 | 类型 | 单位 | 默认 | 范围 | 校准状态 |
|---|---|---|---|---|---|
| `herdingWeight` | number | - | 0.3 | 0..1 | 待校准 |
| `herdingRadius` | int | cell | 3 | 1..10 | 先验 |
| `herdingMinNeighbors` | int | 个 | 3 | 1..10 | 先验 |

确定性算法（邻域统计、方向投票、并列时按方向码升序）见 PRD FR-07b「从众确定性算法」；全程不使用随机数，`"behavior"` 随机域暂不启用。

### 4.3 拥堵

| 参数 | 类型 | 单位 | 默认 | 范围 | 校准状态 |
|---|---|---|---|---|---|
| `cellCapacity` | int | 人/cell | 2 | 1..5 | 先验 |

拥堵等待的确定性机制以 PRD FR-07b 规则 3、§6.2.3 与 §6.2.2 的 `waitingStreak` / `stuckCounter` 为准（等待 → 侧向绕行 → stuck），**不引入额外可调参数**。v2.5-r3 按 §1.1「冲突以 PRD 为准并回改 spec」删除 `congestionWaitSteps`（原 5 步）与 `congestionReroute`（原 true）：两者在 PRD 中无对应机制，且与 `behavior.rerouteCooldown`（20 步）、`behavior.stuckTimeout`（100 步）语义重叠。

### 4.4 移动与状态

| 参数 | 类型 | 单位 | 默认 | 范围 | 校准状态 |
|---|---|---|---|---|---|
| `baseSpeed` | number | cell/s | 1.2 | 0.5..2.0 | 待校准 |
| `smokeSpeedPenalty` | number | 比例/cell | 0.05 | 0..0.2 | 待校准 |
| `stuckTimeout` | int | 步 | 100 | 20..500 | 先验 |
| `incapacitationSmokeDose` | number | ppm·s | 30000 | 5000..100000 | 待校准 |
| `maxCellsPerStep` | int | cell | 2 | 1..3 | 先验 |
| `speedRounding` | enum | - | `half-even` | 固定 | 固定 |
| `removeIncapacitated` | boolean | - | false | - | 先验 |

### 4.5 局部绕行

| 参数 | 类型 | 单位 | 默认 | 范围 | 校准状态 |
|---|---|---|---|---|---|
| `lateralAvoidEnabled` | boolean | - | true | - | 先验 |
| `waitingResetOnRecompute` | boolean | - | true | - | 先验 |
| `lateralPriority` | enum | - | 七方向（见 §5） | 固定 | 已采纳七方向 |

### 4.6 出口选择代价与归一化口径（v2.5-r3，本节为实现权威口径）

评分对象为候选出口 `e`。**缓存粒度是 `(exitId, cell)`**：`F/S/C` 均依赖 Agent 当前 cell，不能按 `(agentId, exitId)` 缓存（1000 Agent × 20 出口 = 2 万次路径回溯，会撞破 200 ms 预算）。§6.2.2 L1 全局流场重算时，为每个出口生成一张**全场累积暴露剂量表** `doseField[e][cell]`（ppm·cell，复杂度 O(nx·ny·E)，与流场同量级），计入 200 ms 重算预算与 `simulation.flowfieldMemoryBudgetMB`；Agent 出口选择按 `(exitId, agentCell)` O(1) 查表并乘自身 `dt_cell`。不每步重算、不预测火烟未来演化；输入全部来自同一流场快照 + 同一步浓度快照，保证同种子可复现。

| 量 | 定义 | 量纲 |
|---|---|---|
| `path(cell→e)` | 从 cell 沿 `e` 的流场 `direction` 逐级走到出口 cell 的序列（含起点、不含出口 cell），长度 `L(cell,e)`；含 `INFINITY` 则该 cell 对 `e` 不可达 | cell |
| `dt_cell` | `(effectiveSpeed > 0) ? 1/effectiveSpeed : 1/behavior.baseSpeed`，`effectiveSpeed = effectiveSpeedMilli/1000`；速度为 0 时回退，不使用 `ε` | s/cell |
| `doseField[e][cell]` | `Σ_{c ∈ path(cell→e)} smokeSnapshot(c)`，L1 重算时全场预计算 | ppm·cell |
| `rawSmokeExposure(e)` | `doseField[e][agentCell] × dt_cell` | ppm·s |
| `rawCrowdDensity(e)` | `(1/K) × Σ_{c ∈ path(agentCell→e) 前 K 个} occupancy(c) / behavior.cellCapacity`，`K = min(8, L)`；按需 O(K·E) | 无量纲 |
| `rawFlowCost(e)` | 流场 `cost` 数组在 `agentCell` 对 `e` 的值，O(1) | cell 数 |

```text
F(e) = rawFlowCost(e) / max(1, max_{e'} rawFlowCost(e'))                 // 0..1
S(e) = min(1, rawSmokeExposure(e) / behavior.incapacitationSmokeDose)    // 0..1
C(e) = rawCrowdDensity(e)                                                // 0..1
cost(e) = α·F(e) + β·S(e) + γ·C(e)                                        // 无量纲
  α = pathing.flowCostWeight, β = pathing.smokeExposureWeight, γ = pathing.crowdWeight
相等判定：|cost(e1) - cost(e2)| < pathing.exitCostEpsilon → exitId 字典序取小
```

约束：

1. 归一化**只作用于出口选择评分**，不改写流场 `cost` 数组（PRD §6.2.10 单位仍为 cell 数）；
2. `smokeSnapshot` 为冻结快照；`dt_cell` 用当前步速度，速度为 0 时回退 `behavior.baseSpeed`（不使用 `ε`，避免 `1/ε` 爆炸值），且不随路径变化；
3. 所有出口不可达时不产生 `cost`，Agent 转 `stuck` 并记录事件；
4. AC-07-15/16 的相等用例按 `F/S/C` 对应相等（或 α/β/γ 置 0）构造，不依赖量纲巧合；
5. `β·S(e)` 与 PRD §6.2.10 的 `smokePenalty`（逐 cell 瞬时惩罚）作用域不同，不构成烟气重复计入；
6. **缓存与性能预算**：`doseField[e]` 用 `float[]` 一维数组（索引 `iy*nx+ix`），与流场同布局；500×500 / 20 出口约 20 MB，计入 `simulation.flowfieldMemoryBudgetMB`。生成在 L1 重算内完成，复杂度 **O(nx·ny·E)**，不得退化为 O(Agent 数 × 出口数 × 路径长度)；1000 Agent / 20 出口同步重选须落在 PRD §6.2.2 的 200 ms 与 5 ms/步预算内，并在 `benchmark.md` 压力场景验证；
7. V0.3 启用救援队时，PRD FR-15 指定的出口优先于 `cost` 最小值（仅作用于出口选择，不改写 `cost` 数组）。

### 4.7 协同模块（`agents.moduleId = coordinated`）运行期参数

`coordinated` 是 `default` 的可选扩展模块（对照实验用），在 `default` 行为之上叠加"发现出口 → 邻居分享 → 信任阈值切换"。三个参数原为 `private static final`，Web 端"应用并重载"永远不生效，v4 起改为 **`init()` 期读取的实例字段**。

| 参数 | 系统属性 | Web 查询参数 | 类型 | 默认 | 范围 | 含义 |
|---|---|---|---|---|---|---|
| `discoverPathCells` | `mason.coordinated.discoverCells` | `coordDiscover` | int | 6 | 1..64 | 沿流场回溯多少 cell 内的出口算"亲眼可见" |
| `shareRadiusCells` | `mason.coordinated.shareRadius` | `coordShare` | int | 4 | 0..32 | 向多少 cell 半径内的邻居分享已知出口（0=不分享） |
| `trustMargin` | `mason.coordinated.trustMargin` | `coordTrust` | number | 0.30 | 0..2 | 采用他人信息所需的代价改进阈值（无量纲，与 §4.6 归一化代价同尺度） |

注入口径：

1. **只在 `init()` 读取**，即 `POST /loadMap`、`GET /loadScenario` 重建模块时生效；仿真中途改属性不回溯已学到的知识；
2. 注入前统一 `clamp` 到上表范围，**越界直接拒绝整组参数**（`ok:false` + 指明哪个参数），不写半套配置；
3. 这三个参数**不写入 `RunManifest`**——它们是实验自变量而非运行语义，须由实验方在报告/论文中连同场景与 `exitFlow` 一起记录；
4. 面板统计经 `moduleInfo()` 暴露，键为 `discoverCells` / `shareRadius` / `trustMargin` / `known`（当前已知出口人数）/ `avgLearnStep`（平均习得步，一位小数，`-1` 表示尚无人获知）。`known` 与 `avgLearnStep` 每步随状态变化，只用于观察，不参与任何判据。

### 4.8 指挥广播（guidance，仿真期人工干预）

**语义**：指挥员宣布"请前往某出口"。这是**一条信息**，不是改道指令——是否采纳由模块决定，采纳后仍受 §4.7 的信任阈值约束。

**接口**

| 位置 | 内容 |
|---|---|
| `SimContext` | `guidanceExit`（出口序号，-1 无）、`guidanceStep`（下发步）、`guidanceVersion`（每次下发/撤销 +1） |
| HTTP | `GET|POST /guidance?exitId=<出口 id>`，`exitId=clear` 撤销；未知 id 返回 `ok:false` + 可用 id 列表 |
| `/state` | 新增 `guidance{exitId,exitIndex,step,consumedByModule}`；`exits[]` 每项新增 `exitId` |
| `/components` | `current.moduleInfo.guidanceAdopted` / `guidanceRejected` |
| 落盘 | `<runDir>/interventions.jsonl`（JSON Lines，**旁路文件**，不属于 output 契约） |

**模块差异**：`AgentModule.consumesGuidance()` 默认 `false`——**`default` 模块完全不读**，因此不开广播时任何场景数值逐位不变（`AC-M1-20b` 用轨迹 SHA-256 钉死）。`coordinated` 覆写为 `true`。

**三条实现护栏（都是踩过坑才定下来的）**

1. **只在版本变化时注入**：若每步强制覆写，agent 会被"指挥偏好"与"现场更优出口"来回拉扯。改为出一条指令注入一次。
2. **被否决即放弃**：注入后若 `assignExits` 实际选的不是广播出口（说明按 `trustMargin` 判定它明显更差），清掉该 agent 的这条知识、之后按自己判断走。**不加这条时实测单人重规划 95 次、整场 899 步超时只出 20/30**；加上后 max=2 次、全员撤离。
3. **不写 `RunManifest`**：广播是实验自变量，由 `interventions.jsonl` 与实验记录承载，不污染运行语义字段。

**实测**（`m1-coordinated-open`，30 agent，3 出口，flow-rate，`trustMargin=0.3`）

| 干预 | 状态 | 步数 | 撤离 |
|---|---|---|---|
| 无引导 | complete | 196 | 30/30 |
| 广播 `exit-east` | complete | **188** | 30/30 |
| 广播 `exit-west` | complete | **263** | 30/30 |

即：引导的价值取决于**出口选择是否合理**（好出口 −4% 时间，差出口 +34%），不是"有指挥就更快"。这条差异正是 §4.7 信任阈值可以做敏感性分析的地方。

### 4.9 出口封堵（blockExit，仿真期人工干预）

**语义**：指挥员宣布某出口**不可用**（烟火封路、结构坍塌、现场管制）。与 §4.8 不同，这不是"一条信息"，而是改环境——出口集合真的变小，所有模块都受影响。

**接口**

| 位置 | 内容 |
|---|---|
| `SimContext` | `pendingExitChange`（volatile）：控制器把 cell 置为不可通行后置 true，内核下一帧消费 |
| HTTP | `GET|POST /blockExit?exitId=<出口 id>`；返回 `blocked / step / exitCellsRemaining / activeExits` |
| 内核 | `SimEngine.updateFacilities`：设施变化 ∪ 人工干预 → `exitSetVersion+1`、`flowTrigger.markExitChanged()`、写 `agent_reroute` |
| `/state` | `exits[]` 与出口 cell 同步收缩（无需新字段） |
| 落盘 | `<runDir>/interventions.jsonl`（`type=exit_block`）+ `events.jsonl`（`agent_reroute`, `reason=exit_set_changed`, `exitCount`） |

**四条实现护栏**

1. **单一收口**：人工封堵不自己改版本号，而是置 `pendingExitChange`，与设施关窗（`exit-blocker`）汇入 `updateFacilities` 同一段。否则两条路径的副作用（版本号、L1 重算、审计事件）迟早对不上。
2. **以 cell 为单位**：按 `grid.exitIds().indexOf` 定位出口，遍历 `exitIndexAt(i)==idx` 调 `clearExitAt`；**闭 0 个 cell 即视为已封闭**并返回 `SIM-002`，重复封堵不会产生第二条事件。
3. **封堵当前引导出口 → 自动撤销引导**：否则 §4.8 的广播会把 agent 往墙里赶。撤销同样 `guidanceVersion+1`，模块据此丢弃旧知识。
4. **不可恢复**：重开出口需要重建 cell 类型与出口索引，留待 V1.2；当前 API 只提供"关"。

**实测**（`m1-coordinated-open`，30 agent，3 出口 → 2 出口，flow-rate，无引导）

| 干预 | 实际封堵步 | 终止 | 步数 | 撤离 | 出口数 |
|---|---|---|---|---|---|
| 无干预 | — | all_terminal | 196 | 30/30 | 3→3 |
| 封堵 `exit-west` | 88 | all_terminal | **304** | 30/30 | 3→2 |
| 封堵 `exit-east` | 79 | all_terminal | **311** | 30/30 | 3→2 |
| 封堵 `exit-west` | 159 | all_terminal | 196 | 30/30 | 3→2 |

读法（这是与 §4.8 相反的结论，值得写进论文）：

- **代价由容量决定，不由"堵哪个"决定**：同为早段封堵，堵差出口 304、堵好出口 311，只差 2%——30 人挤 2 个出口，排队时间压过路径差异。
- **时点是主变量**：同样的出口在 step 159（人已在出口区排队完毕）堵掉，结果与基线**完全一致**（196）——此时封堵只是"关掉一扇没人再走的门"。
- 请求步与实到步的差（20 → 79/88、100/150 → 159）来自 `/state` 轮询粒度与 `speed_40` 推进速度，不是封堵延迟。

**已知限制**：封堵会牺牲出口通行能力，若在早段堵到只剩 1 个出口，可能触发 `SIM-002` 超时——这是物理结果，不做兜底；同一 `runDir` 内多次 `reset` 会让 `interventions.jsonl` 追加到同一文件，需按 `step/time` 区分轮次。

### 4.10 知识状态着色（knowledgeLevel，只读扩展点）

**动机**：§4.7/§4.8 只能给出"已获知 N 人"这类标量；指挥员看不到**哪些人还不知道**，也就无法判断"该不该再喊一次"。本节把认知状态空间化。

**接口**

| 位置 | 内容 |
|---|---|
| `AgentModule` | `default int knowledgeLevel(String agentId)`，默认 `-1`（不提供），**只读、不改行为** |
| `coordinated` | `-1` 未知 / `0` 已知某可用出口 / `1` 已知且采信被指挥的出口；未知 id 或格式不符一律 `-1` |
| `/state` | 新增 `personKnowledge[]`（与 `persons[]` **等长的旁路数组**）与 `knowledge{knownActive,guidedKnown,totalActive}` |
| 前端 | 人员点按等级着色：白=未知、蓝=已知出口、绿=听指挥；面板同时显示覆盖率读数 |

**契约纪律**：`persons[]` 形状**保持 `[x,y,z]` 不变**（旧前端契约由 `AC-M1-01` 锁死），认知等级走同索引的 `personKnowledge[]`。任何"往 persons 里加第 4 位"的写法都会让旧前端与契约测试一起红——这是本轮实际撞到的第一堵墙。

**意义**：与 §4.8 配合，同一屏上能同时读到"指令下达了什么"和"指令传到了谁"，为"再喊一次是否值得"提供判据；也为论文里"信息传播的空间形态"提供可直接截图的证据。

## 5. 方向编码

### 8 方向编码表

| 码 | dx | dy | 名称 | 反向 `(d+4)&7` |
|---|---|---|---|---|
| 0 | 0 | -1 | N | 4 |
| 1 | +1 | -1 | NE | 5 |
| 2 | +1 | 0 | E | 6 |
| 3 | +1 | +1 | SE | 7 |
| 4 | 0 | +1 | S | 0 |
| 5 | -1 | +1 | SW | 1 |
| 6 | -1 | 0 | W | 2 |
| 7 | -1 | -1 | NW | 3 |

坐标系：x 向右增，**y 向下增**（与 MASON ObjectGrid2D 一致）。0 为北，顺时针递增。

运算：反向 `(d+4)&7`，左转 90° `(d+6)&7`，右转 90° `(d+2)&7`。

### 侧向候选方向（七方向，v2.4 已采纳）

| 优先级 | 名称 | 编码 | 说明 |
|---|---|---|---|
| 1 | 左前 | `(facing+7)&7` | 小角度偏离 |
| 2 | 右前 | `(facing+1)&7` | 小角度偏离 |
| 3 | 左 | `(facing+6)&7` | 中角度偏离 |
| 4 | 右 | `(facing+2)&7` | 中角度偏离 |
| 5 | 左后 | `(facing+5)&7` | 大角度偏离 |
| 6 | 右后 | `(facing+3)&7` | 大角度偏离 |
| 7 | 后 | `(facing+4)&7` | 掉头 |

遍历顺序固定，选第一个满足「可通行 + 烟气 ≤ smokeAvoidThreshold + 容量未满」的方向。

## 6. 状态机字段

`AgentOutput` 每帧必须包含：

| 字段 | 类型 | 说明 |
|---|---|---|
| `agentId` | string | `agent-0000` 起连续 |
| `cell` | [ix,iy] | 整数坐标 |
| `velocity` | [vx,vy] | cell/s |
| `state` | enum | moving/waiting/stuck/evacuated/incapacitated |
| `smokeExposure` | number | 累计 ppm·s |
| `facing` | int 0..7 | 朝向 |

## 7. 测试责任

| 测试类型 | 责任 | 覆盖 |
|---|---|---|
| 契约测试 | 本项目 | AgentModule 接口、配置透传、cell 坐标校验 |
| 单元测试 | 智能体模块负责人 | 状态机、累加器、方向选择、tie-break |
| 集成测试 | 本项目 | 模块 + 环境 + 输出链路 |
| 集成回归 | 本项目 | 三场景联调，偏差在 §11 阈值内 |
| 复现测试 | 本项目记录 | 同种子 cell 坐标 100% 相等 |

智能体行为算法正确性由智能体模块负责人负责，本项目只保证集成验收。
