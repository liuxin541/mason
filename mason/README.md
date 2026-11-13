# masonfire — 建筑火灾疏散仿真（MASON 生产包 `com.masonfire`）

MASON 火疏散仿真核心生产包。PRD 基线 **PRD-PROD v2.7（冻结 2026-11-12）**，
已封版里程碑 **V0.3 干预闭环**；本次入库含 Web 可视化服务（阶段 A）与 BIM SPF 解析骨架（阶段 B/B1）。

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
| `building` / `grid` | 几何（M1 内联矩形网格）、网格上限 [500,500] |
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

一键复现校验（5 场景 × 3 次，比对 environmentDigest / configHash / spawnSeed）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/run-m1.ps1
```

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
`/ifc_output/semantic_info.json`(兼容桩)。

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

## 4.2 BIM / IFC 解析（阶段 B 起步，B1）

`com.masonfire.bim.SpfParser` 是零依赖的 ISO-10303-21 STEP SPF 子集解析器（Java 8），
输出「实体类型 + 参数树」中间结构 `SpfModel`，**尚未做 IFC 语义映射**（B2 待
`ifc-subset-v1` 白名单冻结）。支持跨行实体、STEP 字符串转义（含 `\X2\` 中文）、
`#id` 引用、嵌套列表、枚举/数值/带类型参数；空文件或结构损坏抛 `BIM-001`。
可传实体白名单以在大文件上只保留需要的参数树，同时仍统计全量类型分布。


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

- 需求冻结件：`docs/internal/PRD_PROD.md`（**v2.7**，D-6 解冻对齐）；公开版 `docs/PRD.md` 同步
- 验收记录：`docs/internal/v03-acceptance.md`；阶段计划 `docs/internal/v1-roadmap.md`、`next-steps.md`
- Spec 集（`docs/spec/`）：`scenario-config.schema.json`、`output-spec.schema.json`、
  `compare-report.schema.json`、`agent-module.md`、`facility-plugin.md`、`benchmark.md`
- 源码包：`com.masonfire.{core,grid,fire,config,agent,facility,output,analysis,experiment,cli,reproduce,server,bim}`
- 联调证据：`docs/evidence/m1-web/`（HTTP `/state` 样例、浏览器截图、AC-05-01 像素报告）

> D-6 解冻已完成：PRD §7.1 叶子字段补至 **86/86 与 schema 零差异**，并登记偏差 2
> （`junit-vintage-engine` 桥）与偏差 3（`output.json` 内嵌 trajectory + `trajectory.jsonl` 双形态）；
> 未伪造独立复核人签署。
