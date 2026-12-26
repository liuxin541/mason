# LLM 能力层契约（`llm-layer-v1`，V1.3 + V3-14 全楼诊断 + V3-15 复盘报告扩展）

> 维护人：`@liuxin541`。本文是 `docs/spec/` 第七份契约文件，冻结 V1.3「LLM 能力层」的
> 对外口径：**各能力线的输入输出、开关降级、安全边界、错误码与可复现方式**。
> V3-14 新增**只读**的全楼同场 AI 诊断（`llm.review`）；V3-15 新增**只读**的仿真复盘报告（`llm.debrief`），
> 均不改动原有契约。不描述提示词全文（实现见 `com.masonfire.llm.*`，提示词随版本演进，不属于契约）。

## 1. 定位与红线

| 能力线 | 角色 | 是否改变仿真数值 | 默认开关 |
|---|---|---|---|
| 实时分析师（`llm.advice`） | 读局面摘要 → 给态势结论与**可采纳建议** | 否（只有人点「采纳」才走既有 controller 通道） | 关闭（无 key 即禁用） |
| LLM 指挥员（`llm.command`） | 每 N 步读摘要 → 输出干预动作并自动落地 | **是**，但仅 `mode=llm\|heuristic` 时 | `off`（不改变任何既有数值） |
| 场景生成器（`llm.generator`） | 中文需求 → 场景配置 JSON（经真实校验才落盘） | 否（产物是新的场景文件，需人加载） | 关闭（无 key 即禁用） |
| 全楼同场 AI 诊断（`llm.review`） | 全楼事实摘要（四层独立 + 宏观耦合 + 折展同场）→ 结构化诊断与只读建议 | 否（只读，不落任何可执行动作） | 关闭（无 key 即禁用） |
| 仿真复盘报告（`llm.debrief`） | 本次运行最新局面 + `output.json` 指标（收尾后）+ 干预记录 + 在线指挥状态 → 结构化复盘与下一轮实验设想 | 否（只读，不推进/不修改仿真） | 关闭（无 key 即禁用） |

红线：

- **不逐 agent 调用 LLM**；实时分析/指挥只消费 `StateDigest`（结构化局面摘要），不读原始轨迹；
  全楼诊断只消费 `/buildingSummary` 的紧凑筛选摘要（逐层汇总 + 折展同场 + 出口分布），不读原始轨迹；
  复盘报告只消费最近一次 `StateDigest` + 聚合后的 `output.json` 指标（不拷贝逐 agent 大 map）+ 干预/指挥聚合。
- **模型输出一律视为不可信文本**：动作走白名单、参数做区间校验、场景 JSON 必须过
  `ConfigLoader` 真实校验 + 模块白名单、诊断/复盘字段做枚举/条数/长度规范化；前端渲染一律转义。
- **API key 来自 `config/llm.properties`（本地，gitignored）或兼容环境变量**，不入库、不进 `RunManifest`、
  不进日志（`LlmConfig.describe()` 只暴露 `key=set|unset`；审计 jsonl 只记结果字段）。
- 未配置 key 时服务仍可启动，各能力线全部返回 `enabled:false` 并附带提示，既有功能零影响。

## 2. 配置（`config/llm.properties`，兼容环境变量）

本地部署默认读取项目根目录 `config/llm.properties`（gitignored，硅基流动 key/baseUrl/model）；
环境变量仍兼容，查找顺序为环境变量 → `config/llm.properties`（本地不设环境变量即走配置文件）。

| 变量 / 配置键 | 默认 | 含义 |
|---|---|---|
| `MASON_LLM_API_KEY` | （空） | API key；为空或 `off` 时整个 LLM 层关闭 |
| `MASON_LLM_BASE_URL` | `https://api.siliconflow.cn/v1` | OpenAI 兼容 base（拼 `/chat/completions`） |
| `MASON_LLM_MODEL` | `Qwen/Qwen2.5-7B-Instruct` | 模型 id |
| `MASON_LLM_TIMEOUT_MS` | `15000` | 单次调用超时 |
| `MASON_LLM_MAX_CALLS` | `200` | 单进程调用总预算 |

场景生成、全楼诊断与复盘报告单次超时抬到 `max(TIMEOUT_MS, 45000)`（输出是整份 JSON，15s 会稳定触发 `LLM-004`）；
其余调用沿用 `TIMEOUT_MS`。

## 3. HTTP 端点

| 端点 | 方法 | 说明 |
|---|---|---|
| `/llm/advice/latest` | GET | 最近一次分析结果 + 当前 `digest`；`enabled/status/step/advice(droppedSuggestions)...` |
| `/llm/analyze` | POST | 立即分析（忽略节流）；`ok` 表示已受理，结果轮询 `/llm/advice/latest` |
| `/llm/advice/apply` | POST | 采纳一条建议，体 `{"action":"...","params":{...}}`；走与人工点击相同通道，记录落 `<runDir>/llm-applied.jsonl` |
| `/llm/commander` | GET | 状态快照：`mode/llmAvailable/decisions/actionsApplied/actionsFailed/lastDecision/lastError` + `hint` |
| `/llm/commander?mode=off\|heuristic\|llm` | POST | 切模式；`llm` 但无 key 时 `ok:false` 并保持原模式 |
| `/llm/generate` | GET | `enabled/hint/generated[{file,name,scenarioId}]/last` |
| `/llm/generate` | POST | 体 `{"requirement":"..."}`；同步生成（≤3 轮修复）；响应 = `Result.toJson()` + `enabled` + 成功时 `name:"generated/<file>"` |
| `/llm/buildingReview` | GET | `ok/enabled/engineUnsupported/base/hint/last`；`last` 为最近一次成功诊断（含 `review/digest/at/latencyMs/attempts/model`）或 `null` |
| `/llm/buildingReview` | POST | 体 `{"base":"teaching-building"}`；同步执行 `/buildingSummary`（四层独立 + 宏观耦合 + 折展同场）→ 紧凑摘要 → LLM 只读诊断（解析失败最多回喂 1 次）；响应 `ok/status/enabled/base/review/error/latencyMs/attempts/model/digest`，成功附 `at` |
| `/llm/debrief` | GET | `ok/enabled/engineUnsupported/scenarioId/runStatus{loaded,finalized,terminated,step,time,terminationReason}/hint/last`；`last` 为最近一次成功复盘（含 `review/digest/at/latencyMs/attempts/model`）或 `null`；切换/重载场景时清空 `last` |
| `/llm/debrief` | POST | 同步读取当前运行最新 `StateDigest`、`output.json` 指标（若有）、`interventions.jsonl`、`commander.statusJson()` → 紧凑事实摘要 → LLM 只读复盘（解析失败最多回喂 1 次）；未加载场景返回 `status:"no-scenario"` 且不调用模型；响应 `ok/status/enabled/scenarioId/review/error/latencyMs/attempts/model/digest`，成功附 `at`；未收尾时生成阶段性复盘并标注 |

`/llm/generate` 产物落 `scenariosDir/generated/<scenarioId>.json`，`name` 可直接传给
`/loadScenario?name=`。生成失败不落盘。

### 3.1 引擎能力矩阵（通用页面 × 双引擎）

页面 `mason/src/main/resources/com/masonfire/server/fireescape.html` 由老引擎 MASON
（`sim.app.fireescape.FireEscapeHttpServer`，默认 8088，`start.bat`）与新引擎 SimEngine
（`com.masonfire.server.SimHttpServer`，8089，`start-dual.bat`）共用，顶部「⚙️ 引擎」可热切换。
该页面已自 V3-4 起为 **Vue 3 + Vite 单文件构建产物**（源码 `web/src`，`cd web && npm run build` 生成并写回
该 classpath 资源；`mvn -o` 离线构建只用入库的产物，不依赖 node）。接口契约（`/llm/*` 端点、`/state` 字段、
id/class 与中文文案）与迁移前的单文件旧页保持逐项一致。
为让 AI 能力成为**页面能力**而非某个引擎的私有能力，两个引擎注册同名 `/llm/*` 端点：

| 端点 | 新引擎 SimEngine (8089) | 老引擎 MASON (8088) |
|---|---|---|
| `GET /llm/advice/latest` | 完整 | 完整，附 `engine:"legacy-mason"`；摘要由 `LegacyDigestSource` 即时构建 |
| `POST /llm/analyze` | 完整 | 完整（真实调用 `AnalystService`；无 key 返回 `ok:false` + 未配置原因） |
| `POST /llm/advice/apply` | 完整 | 显式拒绝：`ok:false` + `error` 提示切新引擎（老引擎无 guidance/hold/blockExit 原语） |
| `GET/POST /llm/commander` | 完整 | 固定 `mode:"off"`、`modes:"off"`、`llmAvailable:false` + `hint` 提示切新引擎；POST 返回 `ok:false` + `error` |
| `GET /llm/generate` | 完整 | `ok:true, enabled:false, engineUnsupported:true, generated:[], hint`；POST 返回 `ok:false` + `error` |
| `GET/POST /llm/buildingReview` | 完整 | GET `ok:true, enabled:false, engineUnsupported:true, last:null, hint`（提示切新引擎）；POST 返回 `ok:false` + `error` |
| `GET/POST /llm/debrief` | 完整 | GET `ok:true, enabled:false, engineUnsupported:true, runStatus.loaded:false, last:null, hint`（提示切新引擎）；POST 返回 `ok:false` + `error`（老引擎没有新引擎的运行摘要/输出指标事实源，显式不支持） |

老引擎摘要卡口径（`LegacyDigestSource`，`moduleId="legacy-mason"`）：人口、出口坐标（按最近边界给
`exit-<方位>-<序号>` id）、烟气暴露（`Person.getSmokeExposure()` 的 FED 剂量分布，单位与新引擎
ppm·s 不同，仅作相对量级）取真实模型状态；老引擎不统计的出口宽度/指派/各出口流量、干预、stuck/reroute
按契约填 `1.0 / 0 / -1 / 空`，**不估算、不编造**。摘要口径由 `digest.module` 区分，模型输出仍走同一
动作白名单与参数校验（老引擎无 apply 通道，天然只读）。

前端引擎自适应：`/llm/advice/latest` 的响应按**文本 + `JSON.parse`** 判定是否为 JSON——老版本/自定义引擎
对未注册路径会回退为首页 HTML 且 HTTP 200（`IndexHandler` 兜底），不能只看状态码。拿到非 JSON 时 AI 各面板统一显示「当前引擎不提供 AI 能力…请点顶部「⚙️ 引擎」切到新引擎 SimEngine（8089）」并禁用按钮、
停止轮询；`engApply()` 切换引擎时重置标志并立即重新探测；切回支持的引擎后恢复按钮并刷新各面板。
在老引擎的只读模式下：建议按钮显示「仅参考」（不发起 apply）、指挥面板显示切引擎提示、生成面板徽标「不支持」、
全楼诊断面板徽标「不支持」并显示切新引擎提示（`engineUnsupported:true` 时同样禁用「开始整楼诊断」）；
复盘报告面板同样徽标「不支持」、禁用「生成复盘报告」并提示切新引擎（`debriefBadge/debriefStatus/debriefHint`）。

## 4. 结构化输出契约

- **建议动作白名单**（`AdviceParser.ACTIONS`）：`guidance` / `clearGuidance` / `hold` /
  `clearHold` / `blockExit`。白名单外的动作、参数越界、引用摘要中不存在的 `exitId` 均被丢弃
  并计入 `droppedSuggestions`。`severity ∈ {info, warning, critical}`，`confidence ∈ [0,1]`。
- **指挥模式**：`off`（默认）｜`heuristic`（规则基线，确定性）｜`llm`。默认 `everySteps=10`、
  `maxActions=2`、`maxCalls=60`；LLM 异步返回后于下一步落地，不阻塞步进线程。
  落地语义与人工干预一致（`InterventionOps`），`interventions.jsonl` 追加 `actor`
  （`manual` / `heuristic` / `llm`）。
- **场景配置**：生成结果必须通过 `ConfigLoader.load(bytes, sourceName)` 全量 schema + 语义校验，
  且 `agents.moduleId` 经应用层 `ModuleValidator`（`AgentModuleRegistry`）校验；文件名 `scenarioId`
  归一化清洗防路径穿越（`safeId`）。校验错误原样回喂模型，最多 3 轮。
- **全楼诊断**：`severity ∈ {info, warning, critical}`；`summary` 必填（缺失判 `LLM-006`）；
  `bottlenecks ≤ 3`、`recommendations ≤ 4`、`floorNotes ≤ 5`；`priority ∈ {high, medium, low}`
  （非法回落 `medium`）；`confidence ∈ [0,1]`；字段超长截断。诊断只读，不产生任何可执行动作，
  审计写 `outRoot/llm-building-review.jsonl`（不含 key）。
- **复盘报告**：`verdict ∈ {success, partial, failed, inconclusive}`（非法回落 `inconclusive`）；
  `summary` 必填（缺失判 `LLM-006`）；`strengths ≤ 4`、`problems ≤ 3`（`issue/evidence/impact`）、
  `recommendations ≤ 4`（`priority ∈ {high, medium, low}`，非法回落 `medium`；`confidence ∈ [0,1]`）、
  `nextExperiments ≤ 3`；字段超长截断。解析器丢弃建筑几何类静态建议（出口宽度/增设出口/墙体等当前运行
  不可改的属性），只保留可调运行参数/策略类建议与实验。复盘只读，不产生任何可执行动作，审计写
  `outRoot/llm-debrief.jsonl`（不含 key）。

## 5. 错误码

| 码 | 触发 |
|---|---|
| `LLM-001` | 未配置 / 已禁用（无 key 或 `MASON_LLM_API_KEY=off`） |
| `LLM-002` | HTTP 层失败（非 2xx、网络错误） |
| `LLM-003` | 响应解析失败 / 请求体序列化失败 |
| `LLM-004` | 调用超时 / 被中断 |
| `LLM-005` | 回放缺失（录制文件中无对应调用） |
| `LLM-006` | 分析结果解析失败（空响应 / 找不到 JSON 对象 / 非对象） |
| `LLM-009` | 分析调用出现未预期运行时异常 |

## 6. 可复现

`RecordingLlmClient` 按 `(kind, step)` 录制请求/响应到 JSONL；`ReplayLlmClient` 按同键回放，
失败记录还原为同码 `LlmException`。对照实验（`CommanderExperiment`）以录制→回放逐字段一致
作为回归守卫，保证同种子同模型下实验可重放。

## 7. 包边界

`com.masonfire.llm`（含 `advice` / `command` / `digest` / `generator` / `review` / `debrief`）不属于内核包集
`KERNEL`，允许依赖 `core` 与 `agent`/`config` 层；内核不得反向 import `llm`。
无头实验入口 `experiment.CommanderExperiment`（零领域依赖）由应用层
`cli.CommanderExperimentCli` 驱动（`LayerBoundaryTest` 守卫）。

## 8. 真机实测口径（不作为性能或优劣承诺）

模型 `Qwen/Qwen2.5-7B-Instruct`（硅基流动）：

- 指挥三臂（`m1-coordinated.json`，every=10）：`none` 499 步 / evacSec 31.80 / 撤 36 / 失能 4 /
  reroutes 2；`heuristic` 498 步 / 31.80 / 36 / 4 / reroutes 4 / 决策 1；`llm` 500 步 /
  37.80 / 37 / 3 / reroutes 28 / 决策 49 落地 38。**只作机制验证与规则下界对照，不宣称 LLM 更优**。
- 场景生成质量评测（4 个中文需求用例）：4/4 成功，平均 1.5 轮 / 16.4s，结构属性命中 16/16；
  模型偶发首轮 JSON 字符串裸换行，靠错误回喂第 2 轮通过。评测为手动真机 IT
  （`SceneGeneratorEvalIT` / `SceneGeneratorLiveIT`），无 key 时跳过。
- 全楼同场诊断真机（`teaching-building`，硅基流动 `Qwen/Qwen2.5-7B-Instruct`）：4 次 POST 均 `attempts=1`、
  耗时约 38~45s、结构 JSON 通过；前 3 次输出暴露小模型语义归属问题（把整栋楼出口分布误归到楼层、
  把几何墙体计数当疏散障碍），随后在摘要加入 `fieldNotes / keyFacts / exitCountsScope` 并在提示词
  明确出口分流方向，第 4 次（45.4s）正确引用 `exit-right=68 人（60.7%）` 并建议分流，同时对比
  独立逐层 44.3s 与折展同场 138.5s。**只证明机制与结构契约，不宣称 7B 诊断正确率**；输出始终是
  只读参考，可能忽略失能人数等细节，不能替代人工判断。
- 仿真复盘报告真机（新引擎 18089，`scenarios/bim/bim-office-1f.json`，硅基流动 `Qwen/Qwen2.5-7B-Instruct`）：
  运行至 `all_terminal`（step 675 / 67.5s，总 20 人 / 已撤 14 / 失能 6），`cmd=save` 收尾生成 `output.json`，
  连续 4 次 POST 均 `attempts=1`、耗时约 32~38s、结构 JSON 通过。暴露并处理的小模型问题：首轮 strengths
  误写「所有人员已完全撤离出口」（实际 14/20），随后在 `keyFacts` 增加「未全撤」显式口径；
  模型多次建议改「出口宽度/增设出口」等静态几何，随后由解析器黑名单丢弃（最终一轮 recommendations 只剩
  「切换 heuristic 指挥模式」、nextExperiments 只剩 heuristic 对比）；仍残留 7B 乐观表述（strengths 偶发
  「表明系统调度有效/识别失能有效」等无对照因果句）。**只证明机制、结构与只读边界，不宣称 7B 复盘准确率**；
  输出始终是只读参考，不能替代人工判断。审计文件 `llm-debrief.jsonl` 与调用录制 `llm-debrief-calls.jsonl`
  不含 key。
- 结构属性评测只校验数量/枚举，不校验语义贴切与方位约定（如「东北角」的 y 轴方向理解）。