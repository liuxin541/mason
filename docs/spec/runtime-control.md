# 运行期控制接口（Runtime Control HTTP API）

版本：v3.0-spec（已定稿，2026-12-11）  
对应 PRD：公开版 §5.5（FR-23~FR-27）、§6 运行期控制接口；内部版 §6.2.16  
Owner：后端  
最后更新：2026-12-11  
冻结基线：PRD-PROD v2.9（2026-12-08）；v3.0 定稿前已按内部版 §12.1 完成六项自检（见 §10 与内部版 §12.1 记录），独立复核人签署仍待办，属对外发版前置

> v3.0-spec 说明（2026-12-11）：把已实现并已用于实验的三个指挥动作（广播 / 封堵 / 停令）与一个参数通道（热改）
> 从"只存在于代码与内部记录"升为对外契约。本文只描述**服务端语义**，不描述前端实现。
> 观测口径（§8）为分析层约定，**不进入 OutputSpec**，不构成输出格式承诺。

## 1. 范围

本 spec 定义仿真**运行期**（`step > 0` 且未 finalize）可下发的四类控制：

| 通道 | 改动对象 | 语义性质 |
|---|---|---|
| `/reconfigure`（`hot=true`） | 智能体行为参数 | **参数**：改"怎么走"，不改人数、不清零 |
| `/guidance` | 目标出口 / 分流配额 | **宣布**：改"往哪走"，采纳与否由模块信任参数决定 |
| `/blockExit` | 出口可通行性 | **物理**：改"能不能走"，不可恢复 |
| `/hold` | 可移动时间 | **命令**：改"走不走"，被选中者各自消耗步数 |

共同前提：四类通道都只在**同一有效期**内与运行状态相乘——一旦仿真 `finalized`，或出口集合变化导致流场重算，先前宣布的引导即失效。

## 2. 端点总表

| 端点 | 方法 | 幂等 | 失败返回 |
|---|---|---|---|
| `/reconfigure` | POST（JSON body） | 否 | `{"ok":false,"code":..,"error":..}` |
| `/guidance` | GET/POST（query） | 是（同参数重发结果一致） | 同上 |
| `/blockExit` | GET/POST（query） | 否（二次封堵报错） | 同上 |
| `/hold` | GET/POST（query） | 是 | 同上 |

所有端点成功时返回 `ok:true`，并附 `step`（生效步号）与 `interventions`（干预日志文件名，固定 `interventions.jsonl`）。

## 3. `/reconfigure`（热参数改写）

### 请求

```json
{
  "agents": "<moduleId>",
  "hot": true,
  "opts": { "mason.behavior.stopDuty": "0.20" }
}
```

- `agents` 省略时取当前模块；显式给出且与当前模块不同 → 拒绝（`热改不支持同时切换智能体模块`），换模块须走重建。
- `hot=false`（或省略）为**重建**语义：按 `agents`/`fire`/`smoke`/`env` 重新装配，**仿真状态清零、step 归零**。重建不属于干预。
- `opts` 的键**必须**以 `mason.` 开头；非该前缀的键在解析阶段整条丢弃。

### 校验顺序（先拒后改，任一失败不落任何值）

1. body 非 JSON → `JSON 解析失败`；
2. 键不在目标模块 `optionSpecs()` 声明中 → 丢弃并回报 `ignoredOptions[]`（不阻断，不进 `configHash`）；
3. 值越出该 spec 的类型/范围 → `CFG-009`，直接返回，模块值不变；
4. 键存在但 `spec.hot()==false` → `CFG-009`，列出不支持热改的键；
5. `hot=true` 且过滤后 `opts` 为空 → `ok:false`，`error=没有要热改的参数`。

### 响应

```json
{"ok":true,"hot":true,"step":143,"applied":["mason.behavior.stopDuty"],
 "previous":{"mason.behavior.stopDuty":"0.0"},"ignoredOptions":["foo.bar"],
 "note":"参数已热更新（未重建、仿真状态保留）"}
```

### 副作用

- 只改模块内存值 + `SimContext.hotAgentOptions`，**不清零、不重算初始位置、不重置 step**；
- 每键追加一行 `agent-options-hot.jsonl`（`step`/`key`/`old`/`new`），与启动期的 `agent-options.json` 分开；
- 不写 `interventions.jsonl`（参数不是指挥动作）。

### 生效时机

模块在**下一步**读取新值；同一步内已完成的移动不受影响。因此 `step=N` 时下发，第一个受影响的是 `N+1` 步。

## 4. `/guidance`（目标出口广播 / 分流）

### 请求

```
GET /guidance?exitId=bim-exit-041970
GET /guidance?exitId=bim-exit-041970&exitId2=bim-exit-042281&quota=0.6
GET /guidance?exitId=clear
```

| 参数 | 约束 |
|---|---|
| `exitId` | 必须属 `grid.exitIds()`；`clear`/空 = 撤销 |
| `exitId2` | 可选；必须属同集合，且 ≠ `exitId` |
| `quota` | 仅双出口时有效，`0..1` 小数；省略取 1.0 |

### 语义

- **宣布而非命令**：写 `SimContext.guidanceExit/guidanceExit2/guidanceQuota`，由模块在 `consumesGuidance()==true` 时自行决定采纳比例；不采纳的智能体继续按自身流场选择。
- `quota` 是对"去第二出口的人"的上限比例，不是硬分流；实际分布由模块的出口代价与信任权重决定。
- 撤销不改出口可通行性，只清空指针。

### 响应

```json
{"ok":true,"step":120,"exitId":"bim-exit-041970","exitIndex":0,
 "consumedByModule":true,"interventions":"interventions.jsonl"}
```

`consumedByModule=false` 表示**指令已记录但当前模块不消费**（例如纯反应式模块），不是失败。

### 失效条件

出口集合变化（`/blockExit` 封掉被引导出口、设施开窗/关窗）→ `guidanceExit` 置 -1、`guidanceVersion+1`。这是**唯一**的自动失效机制，不做超时衰减（超时属未决项，见 §12）。

## 5. `/blockExit`（出口封堵）

```
POST /blockExit?exitId=bim-exit-041970
```

- 把该出口的全部 cell 置为不可通行（`clearExit=false`），交内核统一收口：`pendingExitChange=true` → 流场/宽度重算 → 写 `agent_reroute`。
- 与设施 `exit-blocker` 走**同一条内核路径**，不另设副作用。
- 已无可用 cell（重复封堵）→ `SIM-002: 出口 X 已封闭`。
- 被封堵出口若正在被引导 → 引导自动失效。
- **不可恢复**：重新开启需重建 `cellType`，留待后续版本；本 spec 不承诺恢复端点。

### 响应

```json
{"ok":true,"blocked":"bim-exit-041970","step":200,
 "exitCellsRemaining":6,"activeExits":["bim-exit-042281","bim-exit-042250"]}
```

`exitCellsRemaining` 是**剩余出口 cell 数**（不是出口个数）；`activeExits` 为剩余出口 id 集合（字典序）。

## 6. `/hold`（就地避险停令）

```
GET /hold?steps=5&scope=all
GET /hold?steps=2&scope=all&period=10              // 占空比：每 10 步停 2 步
GET /hold?steps=2&scope=all&period=10&stagger=1    // 同上，按序号错开相位
GET /hold?steps=0                                  // 解除
```

| 参数 | 取值 | 约束 |
|---|---|---|
| `steps` | 0..200 整数 | `0` = 解除；越界 `CFG-001` |
| `scope` | `all`/`odd`/`even`/`smoky`/`clean`/`queue`/`flow` | 缺省 `all`；其他值 `CFG-001` 并列出合法集 |
| `period` | 0..200 整数 | `0`/省略 = 一次性停令；非 0 = 占空比 |
| `stagger` | 0/1 | **仅** `period>0` 可带；`period=0` 带值 → `CFG-001` |

约束 `steps ≤ period`（占空比里停的步数不能超过周期），违反 → `CFG-001: steps 不能大于 period`。

### scope 判定口径（下发时快照，不逐步重算）

| scope | 判定 | 实现 |
|---|---|---|
| `all` | 全体 `active` | — |
| `odd` / `even` | agent 序号奇偶 | `i & 1` |
| `smoky` / `clean` | **以在场者烟浓度中位数为界**：`smoky = 高于中位数`，`clean = 不高于` | 每次下发重算中位数 |
| `queue` | 面朝方向的前一格已满（`occupancy >= cap`） | 下发时刻快照 |
| `flow` | 面朝方向的前一格未满（= `queue` 的补集） | 下发时刻快照 |

两条口径必须注意：

1. **用中位数而不是绝对阈值**。浓度量级随场景变化（m1 常见 100~300，BIM 更低），固定阈值会导致"烟里根本没人"——首次实测 `smoky` 命中 0 人的原因就是固定阈值 500。中位数分割保证非空，且与"按序号停一半"可直接对照。
2. **选中集合在下发时刻固定**。停令写入的是每个 agent 的剩余步数/周期停步数，之后队列变化不会改变集合。因此 `queue` 在下发时刻若无人被堵，该次停令就是"零命中"——这是可复现的事实，不是缺陷；但用它做实验时必须先核对 `orderHoldAssigned`。

### 语义

- **命令而非宣布**：每个被选中者各自消耗 `steps` 步，用完自动恢复，不需要二次交互；
- 只写 `SimContext.orderHold*` 与 `orderHoldVersion+1`，**不直接改任何 agent**；由模块在下一帧转交移动求解器，与既有指令通道同一收口；
- 与 `mason.behavior.holdSteps` 是同一动作、**不同决定者**：后者由 agent 自己看烟浓度决定，前者由外部下发、无烟条件。两者可同时存在，同时命中时以**外部停令**优先。

### 响应

```json
{"ok":true,"step":220,"orderHoldSteps":2,"orderHoldScope":"all",
 "orderHoldPeriod":10,"orderHoldStagger":1,"orderHoldStep":220,
 "consumedByModule":true,"interventions":"interventions.jsonl"}
```

### 相位口径

占空比用**每人各一个相位计数器**，不是全局步号：

- 计数器初值：`stagger=1` 时 `p_i = i % period`，否则 `p_i = 0`；
- 每次判定：`p_i % period < steps` 则停，随后 `p_i++`；
- 计数器只在该 agent 走到判定点时才推进，因此累计的是**"人步"**而非全局步——掉队者与领跑者会在同一全局步处于不同相位，这正是"错峰"。

`stagger=0` 是所有人同相同步（一起走走停停），`stagger=1` 是相位按序号铺开。两者只差相位，正好隔离出"错峰本身"的效果。

### 响应里的命中数

响应不返回命中人数；命中数在模块侧（`orderHoldAssigned`），可由 `/components` 的 `current.moduleInfo` 读取。实验前必须先看这个值，否则"停令无效"与"停令没选中人"无法区分。

## 7. 干预日志 `interventions.jsonl`

每次成功下发追加一行（写失败不影响仿真，属旁路证据）：

```json
{"step":143,"time":71.5,"type":"hold_duty","exitId":"all:2/10@stagger",
 "exitIndex":-1,"module":"perception","applied":true}
```

| `type` | 触发 |
|---|---|
| `guidance_set` / `guidance_split` / `guidance_clear` | 单出口 / 双出口 / 撤销 |
| `exit_block` | 出口封堵 |
| `hold_order` / `hold_duty` / `hold_clear` | 一次性停令 / 占空比 / 解除 |

`applied` 是模块是否消费该通道的**记录时快照**，事后不随模块状态变化。  
该文件是论文/对比实验的**时刻证据源**：所有"第 N 步下手"的图表都应从这里回读，不从界面取。

## 8. 观测口径（分析层，非契约）

### 8.1 剂量

\[ D(t)=\sum_{s=1}^{t}\ \sum_{i\in \text{在场}(s)} c\big(x_i(s),\,y_i(s),\,z_i(s),\,s\big) \]

- `c` 取该步结束时的烟场，索引顺序**必须**是 `smoke[z][x][y]`（后端按行优先展开，`cols=nx`、`rows=ny`），与 `persons[x,y,z]` 对齐；写成 `[y][x]` 会得到恒 0。
- `在场` 指 `active` 与 `incapacitated`，`escaped`/`dead` 不计；救援队计入（它也在呼吸）。
- 过滤在**后端**完成：`/state` 的 `persons` 只含在场者，前端对每一项都计入，不读状态、不按位置去重——失能者停在原地与救援队同格时各计一次（策略是把"谁还在楼里"的权力留在一处）。
- 单位：烟雾场为无量纲相对浓度，故 D 的量纲是**浓度·步**。只用于**同场景、同人数、同烟模型**的相对比较；跨场景比较无意义。
- 性质：单调不减；斜率 = 当下暴露增速。
- 与消防工程指标的关系：D 是 FEC（累积暴露浓度）的离散近似，**未做毒性换算**，不得当作 FED（有效剂量分数）解读。

### 8.2 影子基线

以"最后一次参数/指令变更"为分叉点 `t0`：

\[ \hat{D}(t)=D(t_0)+\sigma\,(t-t_0) \]

- `σ` 取 `t0` 之前**跨度 ≥8 步**的两个采样点差分；采样总跨度不足 8 步时退到最早一个采样点，用其真实跨度差分（早期干预仍有一条可读的影子线，不因窗口不够就抹平）；只有单点、或两点 `step` 相同，才 `σ=0` 即不画。
- `σ ≤ 0` 时置 0（不预测剂量下降）。
- 读数 `影子 X（±Y%）`，`Y=(D-\hat{D})/\hat{D}`；`\hat{D}=0` 时不显示百分比。

影子基线是**反事实外推**，不是对照组；它的用途是判断"干预后斜率是否真的变了"，不能替代同种子重复实验。

### 8.3 不进入 OutputSpec

上述两项均由前端按 `/state` 现算，`output.json`/`trajectory.jsonl` 不新增剂量字段。是否在 OutputSpec V1.2 收 `dose` 与 `agentOptions`，仍为未决项。

## 9. 失败语义汇总

| 情形 | 返回 |
|---|---|
| 仿真未加载 | `SIM-002: 仿真未加载` |
| 未知出口 | `CFG-001: 未知出口 X（可用: ...）` |
| 分流出口与主出口相同 | `CFG-001: 分流出口不能与主出口相同` |
| `quota` 非 0..1 | `CFG-001: quota 必须在 0..1` |
| `steps`/`period` 越界 | `CFG-001` + 合法区间 |
| `steps > period` | `CFG-001: steps 不能大于 period` |
| `period=0` 带 `stagger` | `CFG-001: stagger 只用于占空比（period>0）` |
| 重复封堵 | `SIM-002: 出口 X 已封闭` |
| 热改键不支持 | `CFG-009` + 键名列表 |
| 热改切模块 | `热改不支持同时切换智能体模块；换模块请走重建` |
| 非 POST 调 `/reconfigure` | `POST required` |

失败一律 `ok:false` 且**不产生半生效状态**：校验全部通过后才落值。

## 10. 测试责任

| 类型 | 覆盖 | 现有用例 |
|---|---|---|
| 单元 | 停令参数边界（steps/period/stagger 相互约束）、只写上下文不改 agent、占空比按人步结算与错相波动 | `HoldOrderTest`（6 条） |
| 单元 | 封堵不变量（cell 全不可通行、引导失效） | `ExitBlockTest` |
| 单元 | 参数 spec 类型/范围（CFG-009） | `AgentOptionSpecTest` |
| 契约 | 热改不重置 step、写 `agent-options-hot.jsonl` | `AgentOptionsTraceTest` |
| 集成 | 热改前缀白名单、未声明键回报 `ignoredOptions`、越界与非热键拒绝 | `SimHttpServerTest`（AC-23-01/02/03/05 段） |
| 集成 | 广播单/双/撤销、未知出口 | `GuidanceBroadcastTest` |
| 集成 | 四通道在 BIM 场景下真下发并回读 `interventions.jsonl` | `BimRuntimeControlTest`（IFC 派生出口 + 广播/停令/封堵三记录 + `agent-options-hot.jsonl` 旁挂，且下发后仿真仍能推进） |
| 集成 | 干预时刻落盘与响应、`/state` 回显三者同源（AC-27-03） | `SimHttpServerTest.interventionStepReadback` |
| 观测 | 剂量索引对齐（`smoke[z][x][y]` × `persons[x,y,z]`）、单调不减、只计在场者、影子斜率与归零（AC-27-01/02/04） | `DoseMathTest`（4 条，含一条不需 node 的静态守卫） |
| 观测 | 块内实现被页面复用（防止改回内联后测试仍在测旧口径） | `DoseMathTest.doseBlockIsPureAndReused` |

观测层用 `node` 求值页面内的 `MASON_DOSE_BEGIN/END` 标记块：项目依赖里没有 JS 引擎，JDK 25 也不带 Nashorn。**本机无 `node` 时这几条 `assumeTrue` 跳过**，CI 无 node 即不计入门禁；静态守卫那条始终执行。

## 11. 实现映射

| 契约 | 实现 |
|---|---|
| 四端点注册 | `com.masonfire.server.SimHttpServer`（`createContext` 第 217~236 行） |
| 广播 | `SimHttpServer.applyGuidance(...)` |
| 停令 | `SimHttpServer.applyHold(...)` |
| 封堵 | `SimHttpServer.applyBlockExit(...)` |
| 热改 | `SimHttpServer$ReconfigureHandler` |
| 干预日志 | `SimHttpServer.appendIntervention(...)` |
| 停令参数解析与校验 | `com.masonfire.core.HoldSpec`（`parse` 返回规格或 `Invalid`，错误串与 HTTP 层一致） |
| 停令落点（每人剩余步数/周期停步数/相位） | `com.masonfire.agent.MovementResolver.setOrderHold(...)` |
| 参数 spec / 热改白名单 | `com.masonfire.agent.AgentOptionSpec`、`AgentModuleRegistry.optionSpecIndex` |
| 观测（剂量/影子） | 前端 `fireescape.html` 内 `MasonDose` 标记块（纯计算：`smokeAt`/`stepSum`/`slopeBefore`/`shadowAt`/`shadowPct`）；页面侧 `doseSample`/`doseSlopeBefore`/`drawDoseChart` 只做攒采样与绘制 |

## 12. 未决事项

1. **引导超时**：当前只有"出口集合变化"会失效，没有 TTL 与信任衰减；是否引入 `guidanceTtlSteps` 未定。
2. **出口重开**：封堵不可逆；是否加 `/unblockExit` 由谁来限制未定。
3. **停令相位参数化**：`stagger` 只有 0/1，未开放相位偏移量；`i % period` 是否固定未定。
4. **剂量入输出**：是否在 OutputSpec V1.2 收 `dose` 字段（当前仅前端）未定。
5. **重建与干预的边界**：`hot=false` 会清零，是否需要"保留状态的重建"未定。
