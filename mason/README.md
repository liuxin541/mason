# masonfire — 建筑火灾疏散仿真（MASON 生产包 `com.masonfire`）

MASON 火疏散仿真核心生产包。PRD 基线 **PRD-PROD v2.8（冻结 2026-11-13）**，
已封版里程碑 **V0.3 干预闭环**；本次入库含 Web 可视化服务（阶段 A）与 V1.0
阶段 B 真 BIM 子集导入 + 3D 几何增强层（B0~B5，FR-01）。

> 本文件为 masonfire 模块的项目级 README（构建 / 运行 / 配置）。仓库根 `README.md`
> 为 vendored MASON 框架文档，与本模块无关。

## 1. 构建

需要 JDK 8+ 字节码目标（构建机可用 JDK 17+），Maven 3.x，已缓存离线依赖。

```bash
# 离线干净构建 + 全量门禁（单元测试、性能独立 fork、JaCoCo 覆盖率 ≥ 0.70、Schema 校验）
cd mason
mvn -o clean verify

# 仅测试（不跑性能 fork）
mvn -o test

# 产出可分发 jar（FR-18 标准构建）
mvn -o clean install
```

`mvn -o clean verify` 必须通过且 JaCoCo `check` 进入 `verify` 阶段：失败即阻断发布（FR-18 AC-18-03）。
产物版本由 `RunManifest`（`projectVersion` / `gitCommit` / `depsHash`）全程可追溯（FR-18 AC-18-02）。

## 2. 运行（CLI，PRD §17）

```bash
# 单次运行
java -cp "target/classes;target/dependency/*" com.masonfire.cli.Main \
     --config scenarios/m1/m1-smoke-basic.json --out runs --tag r1

# 参数扫描（FR-12）
java -cp "target/classes;target/dependency/*" com.masonfire.cli.Main \
     --sweep scenarios/sweep-example.json --out runs

# 干预效果对比报告（FR-17）
java -cp "target/classes;target/dependency/*" com.masonfire.cli.Main \
     --compare-a runs/m1-rescue-baseline-.../output.json \
     --compare-b runs/m1-rescue-.../output.json \
     --compare-out runs/compare-report.json
```

退出码：`0` 成功；`1` 仿真内部异常（SIM-002）；`2` 配置非法（CFG-*）；`3` 扫描部分失败（结果已保留）。
stdout/stderr 强制 UTF-8，避免 Windows 代码页下中文错误码乱码。

## 3. 场景配置（Schema 契约）

配置遵循 `docs/spec/scenario-config.schema.json`（draft-07，冻结件单一来源，随 jar 打包到
classpath `/spec/`）。字段全表见 PRD §7.1。主要段落：

| 段落 | 内容 |
|---|---|
| `building` / `grid` | 几何（内联矩形网格或 `ifc-subset-v1` 目标楼层投影）、网格上限 [500,500] |
| `fireSources` / `fire` / `smoke` | FR-03/04 简化火烟模型参数 |
| `agents` | 智能体数量、种子、模块（FR-07/FR-07b） |
| `exits` | 出口 cell 集合、宽度、动态启停（FR-14） |
| `facilities` | 消防栓 / 窗户 / 出口封闭 / 救援队（FR-13/14/15/16） |
| `rescue` | 救援队最小确定性机制（FR-15） |
| `simulation` / `pathing` / `behavior` | 仿真步长、流场/行为权重 |
| `outputs` | 指标清单、轨迹采样间隔 |
| `visualization` | FR-20 渲染质量档位 / 像素比 / 大场景自动降档（缺省关闭） |

> 配置加载顺序（FR-06）：文件可读 → JSON 解析 → 必填字段 → Schema 校验 → schemaVersion 主版本
> → Jackson 绑定 → 跨字段语义校验（CFG-001 / CFG-003 / CFG-008 / CFG-011）。
> `bimFormat=ifc-subset-v1` 时再由 `ConfigLoader` 走 BIM 分支：解析 IFC → 推导目标楼层
> 网格/出口 → 覆写 `grid.nx/ny` → `inputHash` 取 IFC 文件字节的 SHA-256。

`building` 的 BIM 分支字段（v2.8 新增，既有内联场景无需填写，全部详见
`docs/spec/ifc-subset-v1.md` 与 PRD §7.1）：

| 字段 | 类型 | 口径 |
|---|---|---|
| `building.bimFormat` | string | `ifc-subset-v1` 走真解析；`json-geometry-v1` 走内联矩形（默认） |
| `building.bimPath` | string | 条件必填：IFC SPF 相对路径；绝对路径或含 `..` → `SEC-001`，日志仅留末级目录 |
| `building.storey` | string / int | 目标楼层名或按标高升序的 0-based 序号；缺省首层；z 只用于选层与可视化，不参与网格 |
| `building.origin` | [x,y,z] | 平面原点；`origin[2]` 只用于可视化/楼层对齐 |
| `building.gridMax` | [nx,ny] | 推导网格上限，超 500×500 → `CFG-008`；几何超限 → `BIM-003` |

BIM 分支下 `grid.nx/ny` 与 `exits[].cells` 可省略（由几何推导 / 由门导出）；
`exits[].minItems` 在 v2.8 放宽为 0，配置中显式给出的出口优先于几何候选。
最小可运行样例见 `scenarios/bim/bim-minimal.json`（`scenarios/bim/minimal.ifc`）。

## 4. 示例场景

`scenarios/m1/` 提供可运行示例（每个里程碑至少一个，FR-21 AC-21-03 纳入回归）：

| 场景 | 覆盖 |
|---|---|
| `m1-smoke-basic` | 基础火烟 + 疏散 |
| `m1-no-fire` | 无火源的纯疏散基线 |
| `m1-edge` | 单出口边界情形 |
| `m1-facilities` | 设施闭环（FR-13/14） |
| `m1-rescue` | 动态出口 + 救援队（FR-14/15） |
| `m1-rescue-baseline` | 同几何无设施基线，用于 FR-17 对比 |
| `sweep-example` | FR-12 参数扫描描述 |
| `bim/bim-minimal` | FR-01 最小 IFC（1F，墙/门/楼板，mm 单位）真解析 |
| `bim/bim-office-1f` | FR-01 真实样例 `一号办公楼1.ifc`（6.4 MB / 107,266 实体）目标楼层 1F |
| `bim/bim-office-1f-coord` | 同上几何，`coordinated` 模块（指挥干预对照用，基线 5 例失能） |
| `bim/bim-office-1f-lowrisk` | 同几何低伤亡实验版（HRR 500 kW、`spreadRate=0.6`、`smokeYield=0.05`）：基线 616 步全员撤离、**零失能**，用于干预对照 |

一键复现校验（**7 场景 × 3 次**，比对 environmentDigest / configHash / 逐帧物理状态与 §9 指标；
前 5 个为 M1 内联场景，后 2 个为阶段 B BIM 场景）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/run-m1.ps1
# 跳过重复构建：powershell -ExecutionPolicy Bypass -File scripts/run-m1.ps1 -Repeats 3 -SkipBuild
```

输出 `[M1+BIM] PASS - 7 scenarios x 3 runs reproducible`。BIM 两个场景的
`inputHash` 等于对应 IFC 文件字节的 SHA-256（`bim-office-1f` = `e181a7db…`，
`bim-minimal` = `0e53a598…`），与配置串哈希路径区分。

> 复现脚本比对的是 `environmentDigest` / `configHash` 与逐帧物理状态一致。`bim-minimal` 仍按
> M1 的 `maxSteps=200` 跑（输出 `simulationStatus=timeout` / `terminationReason=max_steps`、
> `incomplete=true`、`exitCode=0`，这只表示导入→仿真→输出链路成功，**不表示疏散完成**）；
> `bim-office-1f` 已把 `maxSteps` 提到 1500，按实测约 676 步跑到 `all_terminal`（详见
> `docs/internal/stage-b-acceptance.md` §5、`stage-b-defects.md` B-D13 与 `next-steps.md` §20）。

## 4.1 Web 可视化（M1，复用原前端）

`com.masonfire.server.SimHttpServer` 是 M1 的 Web 前端服务：用 JDK 内置 `HttpServer` 驱动新引擎，
**复用原 `fireescape.html` 3D 可视化前端**（哑客户端，仅轮询 `/state` 绘制火/烟/墙/出口/人员），
无需改动前端代码。设计依据见 `docs/internal/v03-acceptance.md` 评审结论：新引擎不塞进遗留
`FireEscapeHttpServer`，而在 `com.masonfire` 内新建服务并产出兼容契约（`depth=1,stride=1`；
fire 强度 `[0,1]`→温度 `[293.15,1173]` 以匹配前端火色；smoke 1:1；obstacle `IMPASSABLE→1`；
persons/exits `[x,y,0]`）。

```bash
# 便捷脚本（自动补齐依赖 jar 并启动）
./scripts/run-server.sh --port 8080 --config scenarios/m1/m1-smoke-basic.json

# 或手动（以下均从仓库根 mason/ 执行，classpath 相对当前目录才有效）：
cd mason/mason && mvn -o dependency:copy-dependencies -DincludeScope=runtime -q && cd ../..
CP="mason/mason/target/classes:$(ls mason/mason/target/dependency/*.jar | tr '\n' ':')"
java -Dfile.encoding=UTF-8 -cp "$CP" \
    com.masonfire.server.SimHttpServer --port 8080 --config scenarios/m1/m1-smoke-basic.json
```

浏览器打开 `http://localhost:8080/`。可用控制台/前端按钮：

| 指令 | 作用 |
|---|---|
| `start` / `resume` | 启动 / 继续自动步进 |
| `pause` | 暂停自动步进 |
| `step` | 单步推进（暂停态下） |
| `reset` | 重新加载当前场景并归零 |
| `speed_N` | 调速（每 60ms 步进 N 步） |
| `togglePersons` | 显隐人员 |
| `noFire` | 无火模式（重载并剥离火源） |
| `map_simple` / `map_building` | 加载默认 M1 场景并运行 |
| `save` | 显式收尾：写出本次运行的 `output.json` / 指标归档，并冻结终态画面 |

HTTP 端点：`/`(HTML)、`/state`(兼容契约 JSON)、`/command`(POST `cmd=...`)、
`/scenarios`(M1 场景列表)、`/loadScenario?name=...`(切换场景)、`/smokeVolume?stride=N`(体积烟雾)、
`/bimGeometry`(3D 几何增强层，只读)、`/ifc_output/semantic_info.json`(兼容桩)。

`/bimGeometry` 返回 `available` / `spatialModel=grid2d` / `storeys` / `solids`（最多 2000 个）
/ `solidCount` / `unitMetersPerUnit` / `inputHash` / `warnings`；内联场景或 3D 缺失时返回
`available:false, fallback:"2D"`，**只是不给可视化数据，不影响 `/state` 与仿真**。
B4 已验证 `BuildingGeometry.without3D()` 的 `PlanExtractor` 结果逐 cell 与全量几何一致，
即 3D 不写回流场 / 燃料 / 寻路。

**旧前端地图面板零改动复用**：`/listMaps` 返回 M1 场景文件名列表，`/loadMap?name=...`
按文件名加载同一场景，因此原界面的「地图列表 / 点击加载」可直接用于切换 M1 场景。
在线画图类端点（`/setBoundary`、`/setFireSources`、`/saveMap`、`/uploadMapImage`）在 Web 模式为
**只读降级**（返回 `200 {"ok":false,...}`，不会 404 导致前端报错）：新引擎是场景 JSON 驱动的
确定性仿真，不支持画布改图；需要改地图请编辑 `scenarios/m1/*.json` 后重新加载。

> 说明：`/state.step` 是 **0-based 步序号**（与 CLI 输出契约一致），首次单步后仍为 0；
> 3D 视图退化为单层（`depth=1, floorSlabs=[0]`），体积烟雾为单层投影。
> Web 模式为交互式可视化，默认不写归档；需要正式产物请发 `cmd=save`，或直接用 CLI `--out`。

浏览器视觉验收（AC-05-01，`docs/evidence/m1-web/` 内截图与量化报告）：

```bash
python scripts/verify_web_pixels.py \
  docs/evidence/m1-web/browser-initial.png \
  docs/evidence/m1-web/browser-advanced.png \
  --json docs/evidence/m1-web/pixel-check.json
```

该脚本仅用 Python 标准库解码 8-bit RGB PNG，按白底密度定位 3D 画布，统计火焰/烟气像素与
两帧逐像素 RGB 距离；判据不满足退出码 1、输入异常退出码 2。截图可用本机 Edge 无头模式生成
（`--headless=new --enable-unsafe-swiftshader --use-angle=swiftshader --screenshot=...`），
复现命令见 `docs/evidence/m1-web/e2e-http.md` §3。

## 4.2 BIM / IFC 子集导入（阶段 B，B0~B5，FR-01）

**边界（D-2 回退）**：仿真状态始终是**单层 2D 网格**（`runManifest.spatialModel=grid2d`）；
3D 只作为几何 / 可视化增强层，不写回流场、燃料与寻路。多层、跨层疏散不进 V1.0。
实现纯 Java 8、零新增第三方依赖，生产包 `com.masonfire.bim` 不 import legacy
`sim.app.fireescape.*`。子集口径与维护人（`@liuxin541`）冻结在
`docs/spec/ifc-subset-v1.md`（`docs/spec/` 第六份文件）。

**导入链路**（`GeometryImporter` 为门面）：

```
IFC SPF 文件
  └─ SpfParser           语法层：跨行实体 / STEP 转义(含 \X2\ 中文) / #id / 嵌套列表 / 白名单裁剪
      └─ IfcSubsetImporter  语义层：单位 → 米系数、放置链世界坐标、楼层 / 墙段 / 门 / 楼板 / solid
          └─ BuildingGeometry  不可变几何表（含 without3D() 降级视图）
              ├─ PlanExtractor  目标楼层 → Grid2D + 出口候选 + 燃料覆盖（只读 2D 字段）
              │    └─ ConfigLoader / SimContext → 仿真（BIM 分支替换 rectangle 构造点）
              └─ SimHttpServer /bimGeometry → 可视化（storeys / solids / 标高 / z / 挤出高度）
```

要点：

- **单位**：首个 `.LENGTHUNIT.` 推导米制系数；`IFCSIUNIT(MILLI,METRE)` → `0.001`；
  缺失或不可推导 → `BIM-002`，不猜测换算。
- **坐标**：`IFCLOCALPLACEMENT` 沿父链递归 compose `IFCAXIS2PLACEMENT3D`（平移 + 绕 Z 旋转）；
  `building.origin` 作平面原点，`origin[2]` 只用于可视化。
- **楼层**：按标高升序排序，`building.storey` 支持名称或 0-based 序号，找不到 → `CFG-001`；
  缺省首层。z 只用于选层与可视化，不参与网格。
- **几何主路径**：`IFCPOLYLINE` 中心线 + `IFCEXTRUDEDAREASOLID` / `IFCRECTANGLEPROFILEDEF`
  取墙厚与挤出高度；Brep 封闭壳尽力提取外环，识别不出跳过并记 warning（不崩溃）。
- **2D 投影**：墙段 → `IMPASSABLE`，门 → `DOOR` 与出口候选（边界门优先；无边界门时按距质心
  最远取最多 4 个，按实体 id 确定性排序），静态可通行 cell → fuelLoad=1；
  推导网格或面数超 `gridMax` → `BIM-003`。
- **复现**：`inputHash` = IFC 文件字节 SHA-256（AC-01-04）；同一文件重复导入几何一致。
  `without3D()` 与全量几何的 `PlanExtractor` 结果逐 cell 相同。

错误码（详见 `docs/spec/ifc-subset-v1.md` §错误码与 `docs/internal/stage-b-defects.md`）：

| 码 | 触发 |
|---|---|
| `BIM-001` | 空文件 / SPF 结构损坏 / 非 SPF 格式 |
| `BIM-002` | 单位缺失或不可推导、几何异常、无几何 / `cellSizeM` 非法 |
| `BIM-003` | BIM 推导网格尺寸或面数超 `gridMax` |
| `CFG-001` / `CFG-008` | `bimFormat` 非法、缺 `bimPath` / 未知楼层 / `gridMax` 超 500×500 或非法 |
| `CFG-002` / `CFG-013` | BIM 文件不存在（日志脱敏）/ 出口相邻无可通行 cell |
| `SEC-001` | `bimPath` 绝对路径或含 `..`（日志脱敏，仅留末级目录） |

真实样例实测（IFC2X3，Revit 2020 导出，`一号办公楼1.ifc`）：5 楼层、
111 墙段 / 103 门 / 51 楼板 / 296 个 3D solid，1F 边界
`[-10.12, -8.73, 27.63, 7.72]` m，42 条非致命 warning；`storey=1F` 导出 4 个出口候选。

可直接跑最小与真实样例（从仓库根 `mason/` 执行）：

```bash
java -cp "mason/target/classes;mason/target/dependency/*" com.masonfire.cli.Main \
     --config scenarios/bim/bim-office-1f.json --out runs --tag b5
python scripts/_validate_output.py runs
```

> 注：`bim-office-1f` 的 `maxSteps` 为 1500。该场景一次完整疏散约需 676 步
> （80×37 @0.5 m 单层栅格、4 个由 IFC 外门派生的 1.0 m 出口），沿用 M1 的 200 步
> 会让运行停在 `timeout`、看着像"BIM 跑不动"。`bim-office-1f-coord.json` 是同几何的
> `coordinated` 版本，供指挥干预对照实验使用。
>
> **步数预算不再靠手调**：`core/StepBudget` 按场景规模给出参考步数
> `(nx+ny)·cellSize /(baseSpeed·dt)·1.6`（BIM 1F 约 780 步），`/state.budget` 暴露
> `{maxSteps, step, remaining, estimatedNeed, sufficient, exhausted}`，前端步数条显示
> `已用/预算` 并在预算不足时提示；`SimEngine` 在预算耗尽仍有人未到终态时写
> `budget_exhausted` 日志，避免"静默截断"被误读成仿真跑完。
>
> BIM 三个场景的 `maxSteps` 都是参考步数的显式倍数，倍数即"留多少余量"：

| 场景 | 参考步数 | maxSteps | 倍数 | 实测 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `bim-office-1f` | 780 | 1500 | 1.9× | 676 | 无干预基线 |
| `bim-office-1f-coord` | 780 | 1500 | 1.9× | 675–676 | 协同模块，无干预 |
| `bim-office-1f-lowrisk` | 780 | 2500 | 3.2× | 616 | 低伤亡版；封堵+引导实测 1250 步，故留更大余量 |

> 参考步数是"从最远点到出口"的最坏路径估计，不是预测值；小场景（`m1-*`）人员本就
> 贴着出口出发，实测步数远低于估计，`maxSteps` 保持原来的小值不影响正确性。

字段对账（schema 叶子字段 ↔ PRD §7.1，v2.8 为 88/88 零差异）：

```bash
python scripts/audit_fields.py
```

阶段 B 验收证据、AC-01-01~06 逐条结果与遗留缺陷登记见
`docs/internal/stage-b-acceptance.md` 与 `docs/internal/stage-b-defects.md`；
`mvn -o clean verify` 全量日志存于 `docs/evidence/stage-b/stage-b-verify.log`（哈希见同目录 README）。

## 4.3 V1.3 LLM 能力层（三条线，默认关闭）

契约详见 `docs/spec/llm-layer.md`（`docs/spec/` 第七份）。全部能力只来自环境变量，
**未配置 key 时服务照常启动、三条线返回 `enabled:false`，既有数值零影响**：

```bash
export MASON_LLM_API_KEY=...      # 为空或 off 即关闭整层；key 不入库、不进 manifest
export MASON_LLM_BASE_URL=https://api.siliconflow.cn/v1   # 默认
export MASON_LLM_MODEL=Qwen/Qwen2.5-7B-Instruct           # 默认
export MASON_LLM_TIMEOUT_MS=15000
```

| 能力线 | 前端位置（AI 页签） | 端点 | 说明 |
|---|---|---|---|
| 实时分析师 | 「🤖 AI 态势分析」 | `GET /llm/advice/latest`、`POST /llm/analyze`、`POST /llm/advice/apply` | 读局面摘要给态势/风险/建议；建议只有人点「采纳」才落地 |
| LLM 指挥员 | 「🎖️ AI 指挥员」 | `GET/POST /llm/commander?mode=off\|heuristic\|llm` | 默认 `off`；每 10 步出手，规则基线 `heuristic` / 模型 `llm` |
| 场景生成器 | 「🧪 AI 场景生成」 | `GET/POST /llm/generate` | 中文需求 → 场景 JSON（经 `ConfigLoader` 真校验，≤3 轮错误回喂）；产物在 `scenariosDir/generated/`，可一键加载 |

- **跨引擎通用**：通用页面 `fireescape.html` 由老引擎（`FireEscapeHttpServer`，8088，`start.bat` 默认）
  与新引擎（`SimHttpServer`，8089，`start-dual.bat`）共用。两个引擎都注册同名 `/llm/*` 端点：老引擎提供
  **只读实时分析师**（真实摘要，`engine:"legacy-mason"`），采纳 / 指挥 / 场景生成显式返回不支持并提示切新引擎；
  页面遇到完全没有 `/llm/*` 的旧版/自定义引擎会自动显示「不支持 → 切新引擎」并停刷，而不是静默显示「未配置 LLM」。
  能力矩阵与摘要口径边界见 `docs/spec/llm-layer.md` §3.1。
- 模型输出视为不可信文本：动作白名单 + 参数区间 + 出口存在性校验；场景配置必须通过 schema/语义
  校验与模块注册校验；前端渲染统一转义。
- 错误码 `LLM-001`（未配置）… `LLM-006`（解析失败）见 spec §5；无头对照实验入口
  `com.masonfire.cli.CommanderExperimentCli`（`none / heuristic / llm` 三臂）。
- **诚实边界**：真机实测（Qwen2.5-7B）`llm` 臂耗时与 reroute 均高于 `none`，只作机制验证与
  规则下界对照，不宣称 LLM 更优；场景生成评测 4/4 成功、结构属性 16/16，但只校验数量/枚举，
  不校验语义贴切；真机 IT（`SceneGeneratorLiveIT` / `SceneGeneratorEvalIT`）默认跳过，需显式
  `-Dtest=` 且配置 key 才跑。

统一验收脚本（需已配置 key，服务由脚本自启自停，产物落临时目录）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/llm-acceptance.ps1
```

## 5. 运行产物

每次运行写入 `runs/<scenarioId>-<configHash8>-<tag>/`：

| 文件 | 说明 |
|---|---|
| `output.json` | 完整输出契约（`runManifest` + `trajectory` + `metrics` + `events`），通过 `docs/spec/output-spec.schema.json` 校验 |
| `trajectory.jsonl` | `output.json#/trajectory` 的流式存档（同源采样帧，§7.6） |
| `metrics.json` | §9 指标字典（evac_completion_time / exit_flow / congestion_density / smoke_exposure / reroute_count / facility_usage / rescue_arrival_time 等） |
| `events.jsonl` | 离散事件（agent_evacuated / facility_failed / agent_reroute / rescue_* 等） |
| `manifest.json` | 运行元数据与版本指纹 |
| `frame.png` | FR-05 2D 离屏渲染末帧（可视化不可用不影响仿真） |

结果分析脚本（FR-19，Python 3.10+，依赖见 `scripts/requirements.txt`）：

```bash
python scripts/analyze_sim.py runs/<run-dir>/output.json
python scripts/analyze_sim.py runs/   # 批量
```

输出校验（默认目录 `runs`，无产物返回非 0）：

```bash
python scripts/_validate_output.py runs/gate
```

## 6. 文档与规范

- 需求冻结件：`docs/internal/PRD_PROD.md`（**v2.8**，D-6 解冻对齐 + B0 字段对齐）；
  公开版 `docs/PRD.md` 为 PRD-PUBLIC v2.8
- 验收记录：`docs/internal/v03-acceptance.md`（V0.3）、`stage-b-acceptance.md`（阶段 B B5）
  、`stage-b-defects.md`（阶段 B 遗留缺陷清单，阶段 C C4 闭环输入）
- 阶段计划：`docs/internal/v1-roadmap.md`、`next-steps.md`、`stage-b-plan.md`
- 总方案：`docs/internal/master-plan.md`（现状基线 + 目录清理 + 专用→通用演进总纲）
- 远期演进：`docs/internal/platform-evolution-plan.md`（专用→通用平台 P0~P3 路线，V1.1+ 方向，非 V1.0 承诺）
- 目录清理：`docs/internal/cleanup-plan.md`（分类台账、重复版本核对、分步执行与验收；v1.1 标注 `ifc_output/` 为契约输入、不可清）
- 现状对账：`docs/internal/master-plan-reconciliation.md`（总方案 ↔ 阶段 D 工作树只读对账）
- P1 边界审计：`docs/internal/p1-boundary-audit.md`（包级依赖矩阵、耦合分级、W-01~W-14 拆解工单）
- 阶段 D 专件：`docs/internal/stage-d-components.md`（构件化契约）、
  `stage-d-environment-contract.md`（`environment-v1` 三真相源收口）、
  `stage-d-environment-components.md`（环境构件化、三渲染器、可通行集合门禁）
- 回写记录：`docs/internal/doc-rewrite-record.md`（2026-11-14 事实性口径回写清单）
- Spec 集（`docs/spec/`，**七份**）：`scenario-config.schema.json`、`output-spec.schema.json`、
  `compare-report.schema.json`、`agent-module.md`、`facility-plugin.md`、`benchmark.md`、
  `ifc-subset-v1.md`（v2.8 新增第六份）、`llm-layer.md`（V1.3 新增第七份，维护人 `@liuxin541`）
- 源码包：`com.masonfire.{core,grid,fire,config,agent,facility,output,analysis,experiment,cli,reproduce,server,bim,env,llm}`（`env` 为阶段 D 环境构件包，`llm` 为 V1.3 能力层，含 `advice`/`command`/`digest`/`generator`）
- 联调证据：`docs/evidence/m1-web/`（HTTP `/state` 样例、浏览器截图、AC-05-01 像素报告）、
  `docs/evidence/stage-b/stage-b-verify.log`（阶段 B 全量门禁，归档副本）
- 字段对账：`python scripts/audit_fields.py`（schema 叶子字段 ↔ PRD §7.1）

> D-6 解冻（v2.7）把 §7.1 补至 86/86 零差异，并登记偏差 2（`junit-vintage-engine` 桥）
> 与偏差 3（`output.json` 内嵌 trajectory + `trajectory.jsonl` 双形态）；B0（v2.8）新增
> `building.bimPath` / `building.storey` 后为 **88/88 零差异**。
> D-2 已回退并写实：仿真状态仍单层 2D，3D 仅几何 / 可视化增强层。
> 未伪造独立复核人签署（D-5 仍待指定非 owner 复核人，卡阶段 C7 对外发布）；
> `docs/internal/` 是否 `git add -f` 入库仍待 owner 裁决。
