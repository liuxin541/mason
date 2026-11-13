# M1 Web 可视化联调记录（HTTP / 数据契约 / 浏览器视觉层）

- 日期：2026-11-12
- 对象：`com.masonfire.server.SimHttpServer` + 原 `fireescape.html`（未改一行）
- 场景：`scenarios/m1/m1-smoke-basic.json`（另冒烟加载 `m1-rescue.json`）
- 启动：`./scripts/run-server.sh --port 8081 --config scenarios/m1/m1-smoke-basic.json --out <tmp>`
- 配套样例：[`state-sample.json`](state-sample.json)（真实 `/state` 响应的裁剪快照）

## 1. 已验证（自动化，可重复）

| 项 | 结果 |
|---|---|
| `GET /` | 200，返回自包含 `fireescape.html`（>100 KB，含 `/state` 轮询逻辑） |
| `GET /state` | 200；`depth=1, stride=1`；`fire/smoke/obstacle/inside` 形状 `[1][50][30]`；外墙 `obstacle=1`；`exits=4`；`persons=20`；`fireSourceCount=1` |
| 火/烟渲染数据 | 推进 10 步后 `fire>300K` 有 2 个 cell、`smoke>0.01` 有 25 个 cell（见样例），前端着色输入非平凡 |
| `POST /command` | `start` / `pause` / `resume` / `step` / `reset` / `speed_N` / `togglePersons` / `noFire` / `map_*` / `save` 全部 200 且状态语义正确 |
| `GET /scenarios` | 6 个 M1 场景（含 `m1-rescue.json`、`m1-rescue-baseline.json`） |
| `POST /loadScenario` | 存在→`ok:true` + 自动运行；不存在→`ok:false, "scenario not found"` |
| `GET /listMaps` | 返回 6 个场景文件名；旧前端「地图列表」零改动可用 |
| `POST /loadMap` | 200 并按文件名加载场景；缺失文件名不 404 |
| 只读降级 4 端点 | `/setBoundary` `/setFireSources` `/saveMap` `/uploadMapImage` 均 200 + `ok:false` + 可操作提示，旧前端不抛异常 |
| `GET /smokeVolume` | `stride=1/2` 的 `width/height/depth/stride` 与降采样数组长度正确 |
| `GET /ifc_output/semantic_info.json` | `floorSlabs=[0]`、`originOffset=[0,0,0]`、bbox 6 元 |
| `cmd=save` | 写出 `output.json` 归档；`/state` 标记 `finalized=true` 且**终态人员帧保留**（不被模块关闭清空）；随后 `start` 可自动重载重播 |
| gzip | 大响应 `/state` 带 `Accept-Encoding: gzip` 时正确压缩并可解压解析 |
| 服务端日志 | 无异常、无 `SIM-002`；启动中文日志 UTF-8 正常 |

`SimHttpServerTest`（15 例，JDK HttpClient 打真实随机端口）覆盖以上全部路径，纳入 `mvn -o clean verify` 主执行。

## 2. 门禁实测（2026-11-12）

- `mvn -o clean verify`：**BUILD SUCCESS，200 主测试 + 1 性能独立 fork，0 失败/0 错误**；JaCoCo BUNDLE 行覆盖 **88.97%**、分支 72.78%（门禁 ≥70%）。
- 流场 `best=155ms`（预算 200ms）。
- `run-m1.ps1`：5 场景 × 3 次 digest/configHash 一致，全 PASS。
- `_validate_output.py runs`：15/15 输出 Schema PASS。
- `analyze_sim.py`：正常输出消费 §9 指标；缺失目录 / 损坏 JSON 均**退出码 2 + 清晰报错**（实测）。

## 3. 浏览器视觉验收（2026-11-12 补做，A1 完成）

用本机 Edge 无头模式（`--headless=new`，SwiftShader 软件 WebGL）加载 `http://localhost:8081/` 截图，无需浏览器控制授权、无需联网、未改动前端一行代码。

```bash
./scripts/run-server.sh --port 8081 --config scenarios/m1/m1-smoke-basic.json --out runs/m1shot
"/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe" --headless=new \
  --enable-unsafe-swiftshader --use-angle=swiftshader --window-size=1440,900 \
  --virtual-time-budget=6000  --screenshot=docs/evidence/m1-web/browser-initial.png  http://localhost:8081/
# 加大 virtual-time-budget 后重截，得到推进后帧
  --virtual-time-budget=20000 --screenshot=docs/evidence/m1-web/browser-advanced.png http://localhost:8081/
python scripts/verify_web_pixels.py \
  docs/evidence/m1-web/browser-initial.png docs/evidence/m1-web/browser-advanced.png \
  --json docs/evidence/m1-web/pixel-check.json
```

- 证据：[`browser-initial.png`](browser-initial.png)（步数 51 / 5.1s）、[`browser-advanced.png`](browser-advanced.png)（步数 99 / 9.9s）、[`pixel-check.json`](pixel-check.json)。
- 页面实际渲染：Three.js 3D 视图的墙体、地面、人员灰点、橙色火焰、黑色烟气晕圈，以及右侧楼层平面图（火区菱形扩大）、实时统计（步数/时间/人数/出口数）全部正常，**无黑屏、无空白、无 JS 报错弹窗**。
- 前端加载时自动发 `cmd=map_simple`，服务端按默认场景重载并自动步进，故两帧分别落在 51 / 99 步，构成可对比的推进前后帧。

### 3.1 AC-05-01 像素判据（离线零依赖量化）

`scripts/verify_web_pixels.py` 仅用标准库（`zlib`/`struct`）解码 Chromium 输出的 8-bit RGB PNG，按白底视口密度定位 3D 画布 `(81,115)-(887,674)` = 450,554 像素，统计暖色火焰像素、中性暗色烟气像素，以及两帧逐像素 RGB 欧氏距离。

| 指标 | 初始帧 | 推进后帧 | 判据 | 结果 |
|---|---|---|---|---|
| 火焰像素 | 1739 | 3596 | 两帧 >0 且增长 | ✅ |
| 烟气像素 | 17787 | 33038 | 两帧 >0 | ✅ |
| RGB 距离 ≥60 的像素 | — | 56,945（12.639%） | >0 | ✅ |
| 平均 / 最大 RGB 距离 | — | 37.937 / 408.200 | — | — |

`RESULT: PASS`（退出码 0）。这补上了此前「浏览器 3D 视图未验收」的缺口；2D 离屏单测（`RendererQualityTest` / `OutputContractTest`）仍独立保留。

> 边界说明：本节验收的是**复用旧 `fireescape.html` 的 3D 渲染管线与新 `/state` 数据契约是否匹配**（D-4 / FR-05），**不等于** D-2 要求的「由 IFC 真几何构建的多楼层 BIM 3D 模型」已交付——后者属阶段 B（B4）。

## 4. 阶段 A 退出标准勾选

| 退出项 | 状态 |
|---|---|
| `mvn -o clean verify` BUILD SUCCESS、测试全绿、覆盖率 ≥70% | ✅ |
| `/state` 样例响应入档 | ✅ `state-sample.json` |
| 浏览器联调截图入档 + 像素判据 PASS | ✅ `browser-initial.png` / `browser-advanced.png` / `pixel-check.json`（§3） |
| 按 D-1「做完一起提交」一次性提交 | ⬜ 待 owner 裁决入库规则后执行；当前工作树未提交 |

> 注意：`.gitignore` 忽略 `docs/internal/`，故 `docs/internal/v1-roadmap.md` 与 `docs/internal/PRD_PROD.md` 为本地文档、不随提交入库；本目录 `docs/evidence/` 未被忽略，会随提交入库。若需要 PRD/roadmap 入库，须显式 `git add -f` 或调整忽略规则（owner 决定）。
