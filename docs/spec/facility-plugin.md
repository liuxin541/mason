# FacilityPlugin / FireModelPlugin 接口与 FacilityEffect

版本：v2.7-spec  
对应 PRD：内部版 §6.3、§7.3、FR-03、FR-13/14/15/16/17  
Owner：后端  
最后更新：2026-11-12  
冻结基线：PRD-PROD v2.9（2026-12-08 疏散语义解冻：FR-22 出口通行）；任何修改须升 spec 版本、同步 PRD 并重走 §12.1 双文档对账

> v2.7-spec 变更（2026-11-12，D-6 解冻回写）：冻结基线同步 v2.7；§7.1 字段表已回写设施 5 字段与 visualization 6 字段，本 spec 的插件接口与效果契约不变；`magnitudeUnit` 白名单与 `exit-blocker` 类型口径沿用 v2.6-spec。

> v2.6-spec 变更（2026-11-12，V0.3 落地回写）：补 `extinguisher` 别名与 `exit-blocker` 类型、
> `magnitude`/`magnitudeUnit`/`range`/`activationTime`/`breachSeconds` 字段表、窗户破拆可达性约定、
> `facility_breach_time` 指标、`rescue_unreachable`/`agent_reroute` 事件，以及生产包实现映射。
> 单位白名单越界的错误码统一为 CFG-008（原文档写作 CFG-001，与 §7.5 参数类口径不一致）。

## 1. 插件异常

所有插件方法通过 `PluginException` 上报错误，**不抛 `Throwable`**。隔离层 catch `PluginException`，记录并跳过该插件，不崩溃。

```java
public class PluginException extends Exception {
  private final String errorCode;   // 建议用 MOD-xxx 或 SIM-xxx
  public PluginException(String errorCode, String message) { ... }
  public PluginException(String errorCode, String message, Throwable cause) { ... }
  public String getErrorCode() { return errorCode; }
}
```

## 2. FacilityPlugin 接口

```java
public interface FacilityPlugin {
  String id();
  void init(FacilityConfig cfg, SimContext ctx) throws PluginException;
  void update(SimContext ctx, double dt) throws PluginException;
  FacilityEffect queryEffect(AgentContext agent);
}
```

### 契约约束

1. `id()` 与 `facilities[].facilityId` 对应；
2. `init` 失败：`PluginException("MOD-001", ...)`，该设施禁用，其他设施继续；
3. `update` 失败：`PluginException("SIM-002", ...)`，隔离该设施，记录事件 `facility_failed`；
4. `queryEffect` 必须返回非 null；无效果时返回 `active=false` 的 `FacilityEffect`；
5. 插件不得修改 `SimContext` 中的非自身状态。

## 3. FireModelPlugin 接口

```java
public interface FireModelPlugin {
  String id();
  void init(FireConfig cfg, SimContext ctx) throws PluginException;
  void update(SimContext ctx, double dt) throws PluginException;
}
```

`update` 负责每步更新火焰状态与 `fireBlocked` 数组；异常处理同 FacilityPlugin。

## 4. FacilityEffect 字段

```json
{
  "facilityId": "hydrant-01",
  "effectType": "extinguish",
  "magnitude": 50.0,
  "magnitudeUnit": "kW",
  "range": 5.0,
  "active": true
}
```

| 字段 | 类型 | 单位 | 说明 |
|---|---|---|---|
| `facilityId` | string | - | 设施标识，必须与配置一致 |
| `effectType` | enum | - | `extinguish` / `escape` / `guide` |
| `magnitude` | number | 见 `magnitudeUnit` | 效果数值 |
| `magnitudeUnit` | enum | - | `kW`（消防栓）/ `m`（窗户）/ `person_per_s`（救援队） |

`effectType = "extinguish"` 的作用对象为 `fireIntensity`（FR-03 简化火焰模型），衰减公式与 `fireBlocked` 重算规则见 PRD FR-03；窗户转出口的动态出口约束（`maxExits` / 内存预算 / 流场重算）见 PRD FR-14。
| `range` | number | m | 影响半径 |
| `active` | boolean | - | 是否生效 |

### 白名单约束

| effectType | 允许的 magnitudeUnit | 语义 |
|---|---|---|
| `extinguish` | `kW` | 灭火速率 |
| `escape` | `m` | 可开启/破拆宽度 |
| `guide` | `person_per_s` | 引导容量 |

`magnitudeUnit` 不在对应白名单时，插件 `init` 抛 `PluginException("CFG-008", ...)`
（单位/数值属 §7.5 参数类越界；未知 `facilityId`/`type`/`cell` 才是 CFG-001）。

**扩展性说明**：当前白名单固定；未来扩展需 PRD 变更并更新本文件。不允许插件自定义 `magnitudeUnit`，否则跨设施比较失效。

## 5. 设施类型与默认字段

| facilityType | effectType | magnitudeUnit | 必填配置 | 说明 |
|---|---|---|---|---|
| `hydrant` | `extinguish` | `kW` | `magnitude`（灭火速率）或 `capacity` | 消防栓 / 灭火点；缺省 `magnitude=capacity`，`capacity` 也缺省时取 100 kW |
| `extinguisher` | `extinguish` | `kW` | 同上 | `hydrant` 的**别名**（V0.3c 兼容旧配置）；`FacilityType.of()` 映射为 `HYDRANT` |
| `window` | `escape` | `m` | `magnitude` 或 `capacity`（可开启宽度） | 窗户逃生/破拆点；`breachSeconds` 为破拆耗时 |
| `rescue` | `guide` | `person_per_s` | `magnitude` 或 `capacity`（引导容量） | 救援点（FR-15 的救援队由 `rescue.*` 单独驱动，本类型只承载引导效果） |
| `exit-blocker` | `close` | — | `capacity` 或 `activationTime`（关闭时刻 s） | 出口封闭点；把该 cell 置 `IMPASSABLE` 并清 `exitId` |

### 5.1 通用可选字段（V0.3 落地）

| 字段 | 单位 | 默认 | 语义 |
|---|---|---|---|
| `magnitude` | 见 `magnitudeUnit` | 取 `capacity` | 效果数值（`extinguish` 为 kW） |
| `magnitudeUnit` | enum | 按类型推断 | `kW` / `m` / `person_per_s` 白名单 |
| `range` | cell | 1 | 影响半径（manhattan）；`extinguish` 作用于半径内火焰，`window` 的"到达窗前"判定半径 |
| `activationTime` | s | 0 | 生效时刻；到时前设施不参与效果（FR-16） |
| `breachSeconds` | s | 0 | 窗户破拆累计耗时；0 表示可立即开启（AC-14-02） |

### 5.2 窗户破拆的可达性约定

建筑外墙 cell 在 `Grid2D` 中为 `IMPASSABLE`，Agent 在破拆前无法站上去。因此破拆触发条件为
**Agent 当前位置与该窗户 cell 的 manhattan 距离 ≤ `range`（默认 1，即脚下或 4 邻域）**，
而非严格"cell 相同"。该约定只影响破拆判定，不改变网格可通行性语义。

## 6. 事件

| 事件 | 触发 |
|---|---|
| `facility_used` | Agent 实际使用设施（进入范围且效果生效）；`extras.effectType` ∈ `extinguish`/`escape`/`close` |
| `facility_failed` | 插件 init/update 抛 PluginException，或设施状态异常（同时写 `runManifest.errorCodes`） |
| `agent_reroute` | 出口集合变化（窗户开启 / 出口封闭）后触发流场重算 |
| `rescue_arrived` | 救援队 Agent 到达目标区（AC-15-03） |
| `rescue_spawn_failed` | `entryCell` 持续不可通行超过 `spawnTimeoutSteps`（AC-15-06） |
| `rescue_unreachable` | 救援队连续无进展超过 `spawnTimeoutSteps`，目标不可达（AC-15-02） |

## 7. 指标

| 指标 | 口径 |
|---|---|
| `facility_usage` | 使用次数 / 可用次数 × 100（%），按 facilityId 统计；无设施时为 `{}`（对外记 N/A） |
| `facility_breach_time` | 窗户破拆累计秒数，按 facilityId；**仅在破拆完成（已开启）时写出** |
| `rescue_arrival_time` | 救援队首次到达目标区时间（s）；未到达记 `null` |

## 8. 测试责任

| 测试类型 | 覆盖 |
|---|---|
| 单元测试 | `FacilityPluginTest`（单位白名单/清除阻断/异常隔离/usage）、`DynamicExitTest`（破拆/CFG-011/CFG-012/关闭出口）、`RescueDirectorTest`（进入/搜索/引导/到达/失败）、`FacilityConfigTest`（CFG-001/CFG-008） |
| 异常隔离 | PluginException 不影响其他设施 |
| 契约测试 | FacilityEffect 字段与白名单校验 |
| 集成测试 | `scenarios/m1/m1-facilities.json`（FR-13/14）、`m1-rescue.json`（FR-14/15）随 `scripts/run-m1.ps1` 做 3 次复现 + Schema 校验 |

## 9. 实现映射（生产包 `com.masonfire`）

| 契约 | 实现类 |
|---|---|
| `FacilityPlugin` / `FacilityEffect` / `FacilitySpec` | `facility/*.java` |
| 注册与异常隔离、指标汇总 | `facility/FacilityRegistry.java` |
| `hydrant` / `extinguisher` | `facility/HydrantPlugin.java` |
| `window` | `facility/WindowPlugin.java` |
| `exit-blocker` | `facility/ExitBlockerPlugin.java` |
| `rescue` | `facility/RescuePlugin.java` |
| 救援队最小确定性机制（FR-15） | `agent/RescueDirector.java` |
