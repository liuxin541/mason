# ifc-subset-v1：IFC SPF 子集导入规范（B0 冻结件）

版本：`ifc-subset-v1-spec` v1.0  
冻结日期：2026-11-13  
冻结基线：PRD-PROD v2.9（2026-12-08 疏散语义解冻：FR-22 出口通行）  
维护人（§16-2 / D-7 裁决）：`@liuxin541`（owner 兼任）  
适用范围：FR-01 `ifc-subset-v1` 真解析（V1.0 / M4），阶段 B B2~B5  
实现：`com.masonfire.bim`（纯 Java 8、零新增第三方依赖、不 import `sim.app.fireescape.*`）

> 本文件是 `docs/spec/` 的**第六份**文件（前五份见 PRD §1.1）。它只定义 BIM 输入侧的
> 子集口径与错误码，不改变任何 FR / AC / TC 编号，不改变仿真状态为**单层 2D 网格**的约定
> （PRD v2.8 §3 / §16-10、公开版 §2 非目标）。3D 几何仅是可视化增强层，不写回流场 / 燃料 / 寻路。

---

## 1. 输入与格式

| 项 | 口径 |
|---|---|
| 文件格式 | ISO-10303-21 STEP Physical File（SPF），`HEADER;` / `DATA;` / `ENDSEC;` / `END-ISO-10303-21;` |
| 支持的 IFC Schema | `IFC2X3`（实测样例：Revit 2020 导出）；`IFC4` 若实体签名兼容则尽力解析，不承诺 |
| 编码 | UTF-8 / ISO-8859-1 严格解码；非法字节按 BIM-001 拒绝 |
| 文件大小 | 无硬上限；白名单裁剪后只保留白名单实体的参数树，其余仅计类型数 |
| 不支持格式 | 非 SPF（IFCXML / glTF / OBJ / `json-geometry-v1` 走既有内联路径）→ **BIM-001** |

`SpfParser`（B1）负责语法层：实体行跨行续接、`/* */` 注释、`$` / `*` / `#id` /
嵌套列表 / 枚举 / 带类型参数 / STEP 字符串转义（`''`、`\X2\…\X0\`、`\S\`、`\X\`）。
本规范只约束**语义映射层**（B2）与**2D 提取层**（B3）。

---

## 2. 实体白名单（冻结）

构造 `SpfParser` 时传入下表的类型集合；**只有白名单实体保留参数树**，其余实体的类型与数量
仍计入 `SpfModel.typeCounts()`，供统计对账和警告，但不解释参数。

分组后的白名单（大写、共 34 类）：

| 组 | 实体 | 参数位置（0-based） | 用途 |
|---|---|---|---|
| 上下文/单位 | `IFCPROJECT` | 8 = `IFCUNITASSIGNMENT` 引用（兼容检索全部参数） | 定位单位上下文 |
| | `IFCSITE` | 5 = 放置 | 保留，暂不参与网格 |
| | `IFCUNITASSIGNMENT` | 0 = 单位引用列表 | 长度单位 |
| | `IFCSIUNIT` | 1 = 单位类型（`.LENGTHUNIT.`）、2 = 前缀（`.MILLI.`）、3 = 名称（`.METRE.`） | 长度 → 米 |
| | `IFCCONVERSIONBASEDUNIT` | 1 = 单位类型、3 = `IFCMEASUREWITHUNIT` 引用 | 转换型长度单位 |
| | `IFCMEASUREWITHUNIT` | 0 = 带类型数值（如 `IFCRATIOMEASURE(0.01745)`）、1 = 基准单位引用 | 换算系数 |
| | `IFCDIMENSIONALEXPONENTS` | 7 个指数 | 仅供校验，不换算 |
| | `IFCGEOMETRICREPRESENTATIONCONTEXT` / `IFCGEOMETRICREPRESENTATIONSUBCONTEXT` | — | 保留，精度只读 |
| 空间 | `IFCBUILDINGSTOREY` | 2 = 名称、5 = 放置引用、9 = 标高（模型长度单位） | 目标楼层 |
| 构件 | `IFCWALL` / `IFCWALLSTANDARDCASE` | 5 = 放置、6 = 产品形状 | 墙段 |
| | `IFCDOOR` | 5 = 放置、6 = 产品形状、8 = 宽、9 = 高（模型长度单位） | 门 / 出口候选 |
| | `IFCSLAB` | 5 = 放置、6 = 产品形状 | 楼板轮廓（可燃区 / 3D） |
| 放置 | `IFCLOCALPLACEMENT` | 0 = 父放置（可 `$`）、1 = 轴放置 | 递归世界坐标 |
| | `IFCAXIS2PLACEMENT3D` | 0 = 点、1 = 轴方向、2 = 参考方向 | 平移 + Z 轴旋转 |
| | `IFCAXIS2PLACEMENT2D` | 0 = 点、1 = 参考方向 | 剖面局部坐标 |
| | `IFCCARTESIANPOINT` | 0 = 数值列表（2 或 3 分量） | 坐标 |
| | `IFCDIRECTION` | 0 = 数值列表（2 或 3 分量） | 方向 |
| | `IFCCARTESIANTRANSFORMATIONOPERATOR3D` | 2 = 平移点、3 = 比例 | 映射实例（尽力） |
| 几何 | `IFCPRODUCTDEFINITIONSHAPE` | 2 = 形状表示引用列表 | 形状入口 |
| | `IFCSHAPEREPRESENTATION` | 1 = 标识（`Axis` / `Body`）、3 = 表示项引用列表 | 区分轴/体 |
| | `IFCREPRESENTATIONMAP` | 1 = 被映射的 `IFCSHAPEREPRESENTATION` | 映射几何 |
| | `IFCMAPPEDITEM` | 0 = 表示映射、1 = 目标变换 | 映射几何 |
| | `IFCFACETEDBREP` / `IFCCLOSEDSHELL` / `IFCFACE` / `IFCFACEOUTERBOUND` | — | Brep 外环尽力提取 |
| | `IFCPOLYLOOP` / `IFCPOLYLINE` | 0 = 点引用列表 | 轮廓 / 墙中心线 |
| | `IFCEXTRUDEDAREASOLID` | 0 = 剖面、1 = 放置、2 = 拉伸方向、3 = 拉伸深度 | 高度 / 3D 体 |
| | `IFCRECTANGLEPROFILEDEF` | 2 = 2D 放置、3 = XDim、4 = YDim | 墙厚 / 3D 体 |
| | `IFCARBITRARYCLOSEDPROFILEDEF` / `IFCARBITRARYPROFILEDEFWITHVOIDS` | 2 = 外环曲线 | 多边形轮廓 |

**非白名单**：`IFCPROPERTYSET` / `IFCPROPERTYSINGLEVALUE` / `IFCMATERIAL*` /
`IFCSTYLEDITEM` / `IFCREL*` / `IFCOWNERHISTORY` / `IFCAPPLICATION` 等一律跳过参数树，
只保留类型计数。

### B0 对草案的两处增补（记录理由）

1. **新增 `IFCRELCONTAINEDINSPATIALSTRUCTURE` 的替代方案**：草案把 `IFCREL*` 全排除，
   但楼层归属需要空间容器关系。实测本样例的构件放置链祖先中**直接包含楼层放置**
   （5 个 `IFCBUILDINGSTOREY` 的放置引用分别为 `#122/#129/#135/#141/#147`），
   115 墙 / 103 门全部可由祖先链判定楼层，故**不增补 REL 实体**，改用放置链祖先匹配；
   匹配失败时按标高带兜底，并记警告。
2. **新增 `IFCGEOMETRICREPRESENTATION*CONTEXT`、`IFCCARTESIANTRANSFORMATIONOPERATOR3D`、
   `IFCARBITRARYPROFILEDEFWITHVOIDS`**：映射表示与 Brep 降级路径需要跟随这些引用，
   否则 `IFCMAPPEDITEM` 会断链。均为「尽力解析」，失败不阻断。

---

## 3. 单位与坐标口径

1. **长度单位**：从 `IFCPROJECT` 找到 `IFCUNITASSIGNMENT`，取其单位列表中
   **首个 `.LENGTHUNIT.` 实体**换算为米：
   - `IFCSIUNIT(*, .LENGTHUNIT., <prefix>, .METRE.)` → `prefix`：
     `$`/`.NONE.`=1、`.MILLI.`=1e-3、`.CENTI.`=1e-2、`.DECI.`=1e-1、`.KILO.`=1e3；
   - `IFCCONVERSIONBASEDUNIT(..., .LENGTHUNIT., ..., #measure)` →
     `#measure` 的数值 × 其基准单位系数（递归，带环检测）；
   - 其余名称（英寸/英尺等）或缺失 / 无法求系数 → **BIM-002**，不猜测换算。
   - 实测样例首个长度单位为 `#42 = IFCSIUNIT(*,.LENGTHUNIT.,.MILLI.,.METRE.)`，系数 `0.001`；
     同一 UNITASSIGNMENT 中另有 `.METRE.` / `.DECI.` 长度单位，按「首个优先」规则取毫米，
     与模型中坐标量级（如 `15700.`）一致。
2. **世界坐标**：构件局部坐标沿 `IFCLOCALPLACEMENT` 父链递归求解。
   每个 `IFCAXIS2PLACEMENT3D` 的 `RefDirection` 给出局部 X 轴，`Axis` 给出局部 Z 轴，
   本版只实现**绕 Z 轴的 2D 旋转 + 平移**（`Y = Z × X`）；当 `Axis` 不是 `(0,0,±1)` 时
   记警告并按单位阵处理，不静默投影。
   公式：`world = parent.world + parent.R · local.point`，`R_world = parent.R · R_local`。
3. **全部几何数值乘以上述系数化为米**；`building.origin`（配置，单位 m）作为平面原点，
   网格坐标 `ix = floor((x_m - origin[0]) / cellSizeM)`，`iy` 同理；`origin[2]` 只用于
   楼层标高对齐与可视化，**不参与网格索引**。
4. **楼层标高**：`IFCBUILDINGSTOREY` 参数 9 × 长度系数（米），按标高升序编号 0..N-1。

---

## 4. 语义映射（B2 → `BuildingGeometry`）

| 产物 | 规则 |
|---|---|
| `UnitContext` | 系数 + 来源实体 id；缺失/未知 → BIM-002 |
| `Placement` | 世界 `(x,y,z)`（米）+ 2D 旋转矩阵 |
| `Storey` | id / 名称 / 标高（米）/ 放置引用；按标高升序 |
| `WallSegment` | `Axis/Curve2D` 的 `IFCPOLYLINE` 相邻点两两成段，端点经构件放置变换为世界米坐标；厚度取该墙 `Body` 中 `IFCRECTANGLEPROFILEDEF.YDim` 的最小值，缺省 0.25 m；高度取挤出深度最大值。无 Axis 时退回 Brep 外环包围盒主轴，仍失败则跳过 + 警告 |
| `DoorOpening` | 构件放置的世界点；宽/高取参数 8/9 × 系数；缺省记警告 |
| `Slab` | `Body` 轮廓多边形（世界米）；Brep 只取外环，识别不出记警告 |
| `Solid3D` | 由 `IFCEXTRUDEDAREASOLID` + 剖面轮廓 + 放置生成：`{storey, kind, polygonXY, baseZ, heightM}`；**仅供 B4 可视化** |
| `warnings` | 无法识别的几何、自交轮廓、开口未匹配、Brep 降级、非 Z 轴向等；只跳过受影响区域，不崩溃 |

### V1.0 主路径取舍（风险 §7）

- 主路径：`Axis` 中心线 + `IFCEXTRUDEDAREASOLID` / `IFCRECTANGLEPROFILEDEF` / 多边形轮廓。
- Brep 封闭壳：只尽力取 `IFCFACEOUTERBOUND → IFCPOLYLOOP` 的外环投影；识别不出记警告、
  该构件跳过，**不阻断导入**。实测样例中墙体 115/115 均有 `Axis`，故主路径覆盖率 100%。
- 多层 / 跨层疏散、楼梯通行、3D 体素作为仿真状态：均不在本白名单范围（V1.1+）。

---

## 5. 目标楼层 2D 提取（B3 → `PlanExtractor`）

1. **选层**：`building.storey` 缺省首层（标高最小）；字符串按楼层名称精确匹配，
   整数按标高升序序号（0-based）；找不到 → **CFG-001**（`$.building.storey`）并列出可用楼层。
2. **包围盒**：取目标楼层墙段端点与楼板轮廓的 XY 包围盒，四周留 2 cell 边距。
3. **网格尺寸**：`nx = ceil(width_m / cellSizeM) + 2*margin`，`ny` 同理；
   `nx > building.gridMax[0]` 或 `ny > gridMax[1]`，或墙段/门面数超过 `gridMax` 面积
   → **BIM-003**；`nx/ny > 500` 亦按 BIM-003（硬上限由 CFG-008 在配置期挡住）。
4. **栅格化**：默认 `FLOOR`；最外一圈 `IMPASSABLE`；墙段按厚度膨胀后栅格化为 `IMPASSABLE`；
   门 cell 标 `DOOR`（可通行）；**出口候选** = 门 cell 中外侧靠近网格边界者（`EXIT`），
   若一个都没有，取距楼层平面质心最远的门作为出口候选并记警告。
5. **燃料**：静态可通行且落在楼层轮廓内的 cell `fuelLoad = 1.0`，其余 0（与 FR-02 内联 FuelMap 对齐）。
6. **出口覆盖**：配置 `exits[]` 显式给出的 cell 优先覆盖推导结果；导出后复用
   `Grid2D.firstInvalidExit()` 校验相邻可通行（CFG-013）。

### 配置分支

| 字段 | `json-geometry-v1` | `ifc-subset-v1` |
|---|---|---|
| `building.bimPath` | 不适用 | **必填**；相对路径，`..`/绝对路径 → SEC-001 |
| `building.storey` | 不适用 | 可选（string 或 int） |
| `grid.nx/ny` | 必填 | 可省（由几何推导）；给出则以配置值为上限校验 |
| `exits[].cells` | 必填 | 可省（由门导出） |
| `inputHash` | 规范化配置串 + `geometry-v1-inline` | **BIM 文件字节的 SHA-256**（AC-01-04） |

BIM 文件路径解析顺序：场景文件所在目录 → 逐级祖先目录（最多 4 级）→ 当前工作目录及其祖先。
日志只输出末级目录 + 文件名（§7.6 脱敏）。

---

## 6. 错误码

| 码 | 触发 | 处置 |
|---|---|---|
| `BIM-001` | 空文件 / SPF 结构损坏 / 不支持格式 / 文件不可读 | 拒绝导入（配置期包装为同名 `ConfigException`） |
| `BIM-002` | 长度单位缺失 / 不可推导 / 未知单位 / 几何异常拒绝项 | 拒绝导入 |
| `BIM-003` | 推导网格或几何面数超 `building.gridMax` 或 500×500 硬上限 | 拒绝导入 |
| `CFG-001` | `bimFormat` 非白名单；`bimPath` 缺失；`storey` 找不到；绑定失败 | 配置拒绝 |
| `CFG-008` | `gridMax` 超 500×500 / 非法；`cellSizeM ≤ 0` | 配置拒绝 |
| `CFG-013` | 出口 cell 无相邻可通行 cell | 配置拒绝 |
| `SEC-001` | `bimPath` 含 `..` / 绝对路径 / 越出工作区 | 拒绝并记录 |
| 警告 | Brep 降级、开口未匹配、非 Z 轴向、自交轮廓 | 跳过受影响区域，不崩溃 |

---

## 7. 3D 增强层边界（B4）

`BuildingGeometry.solids()` 携带 `z` / 挤出高度 / 楼层标高，供 Web 建模视图消费；
服务端 `/bimGeometry` 输出该表。**3D 数据不进入 `Grid2D`、`FireModel`、`SmokeModel`、
`FlowFieldSet` 与路径计算**；为验证这一点，`PlanExtractor` 只读 2D 字段，
`BuildingGeometry.without3D()` 用于降级对照。几何缺失 / 前端不支持时回落既有 2D 帧渲染并记警告
（FR-05 降级路径），不影响仿真指标。

---

## 8. 变更规则

本文件为冻结件。修改须：升 spec 版本 → 同步 `scenario-config.schema.json` → 回写 PRD §7.1
与公开版最小契约 → 重跑 schema↔§7.1 字段对账（零差异）→ 走 §12.1 双文档对账 → 在变更记录署名。
维护人：`@liuxin541`。
