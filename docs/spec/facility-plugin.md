# FacilityPlugin / FireModelPlugin 接口与 FacilityEffect

版本：v2.5-spec  
对应 PRD：内部版 §6.3、§7.3、FR-03  
Owner：后端  
最后更新：2026-11-10  
冻结基线：PRD-PROD v2.5-r3（2026-11-10 正式冻结）；任何修改须升 spec 版本、同步 PRD 并重走 §12.1 双文档对账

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

`magnitudeUnit` 不在对应白名单时，插件 `init` 抛 `PluginException("CFG-001", ...)`。

**扩展性说明**：当前白名单固定；未来扩展需 PRD 变更并更新本文件。不允许插件自定义 `magnitudeUnit`，否则跨设施比较失效。

## 5. 设施类型与默认字段

| facilityType | effectType | magnitudeUnit | 必填配置 | 说明 |
|---|---|---|---|---|
| `hydrant` | `extinguish` | `kW` | `capacity`（灭火速率上限） | 消防栓 |
| `window` | `escape` | `m` | `capacity`（可开启宽度） | 窗户逃生/破拆点 |
| `rescue` | `guide` | `person_per_s` | `capacity`（引导容量） | 救援队 |

## 6. 事件

| 事件 | 触发 |
|---|---|
| `facility_used` | Agent 实际使用设施（进入范围且效果生效） |
| `facility_failed` | 插件 update 抛 PluginException，或设施状态异常 |
| `rescue_arrived` | 救援队 Agent 到达目标区 |

## 7. 指标

| 指标 | 口径 |
|---|---|
| `facility_usage` | 使用次数 / 可用次数，按 facilityId 统计 |
| `rescue_arrival_time` | 救援队 Agent 到达目标区时间，未到达记 null |

## 8. 测试责任

| 测试类型 | 覆盖 |
|---|---|
| 单元测试 | 每种 facilityType 的 init/update/queryEffect |
| 异常隔离 | PluginException 不影响其他设施 |
| 契约测试 | FacilityEffect 字段与白名单校验 |
| 集成测试 | 设施 + Agent + 输出链路 |
