# 统一准星拾取 Raycast 重构方案

## 文档定位

本文描述目标架构和迁移方案，不代表当前源码已经完成重构。当前实现与本文方案不一致的部分，必须按本文重新设计后再实施。

本次重构只处理射线、目标选择、遮挡和目标比对。本文不要求现在修改代码，也不把现有兼容实现包装成最终方案。

## 目标

统一解决以下问题：

- 放置、挖掘、方块交互、实体交互和攻击使用同一套准星拾取基础设施。
- 返回类似 Minecraft `HitResult` / `BlockHitResult` / `EntityHitResult` 的不可变命中对象。
- 在统一入口内处理眼高、位置误差、`0.03` 补偿、朝向候选、客户端版本和实体插值。
- 对预期目标进行统一比对，避免每个检测重复实现一套射线。
- 保留 `Reach` 和 `Hitboxes` 的独立检测身份、VL、队列和处罚语义。
- 删除重复的邻居可见性算法和旧 Rotation/Interact 几何检测。
- 在数据不完整时返回 `UNKNOWN`，不把不完整输入转换成确定违规。

## 现有问题

当前 `Interact` 和 `RotationPlace` 解决的是两个不同问题：

| 项目 | Interact | RotationPlace |
| --- | --- | --- |
| 射线方向 | 目标中心和邻居路径 | 玩家实际视角 |
| 玩家朝向 | 不作为主要命中条件 | 作为主要命中条件 |
| 方块形状 | 常使用整格盒或可见性路径 | 使用目标形状求交 |
| 遮挡 | 中心射线和邻居搜索 | 最近形状交点 |
| 点击面 | 影响搜索路径 | 直接参与校验 |
| 搜索方式 | 最多 30 步邻居遍历 | DDA/线段求交 |
| 眼高候选 | 支持 | 支持 |
| `0.03` 位置不确定性 | 不完整 | 不完整 |

这会造成同一个动作在不同检测中得到不同结论：一个检测认为目标“存在可见路径”，另一个检测认为玩家“没有瞄准目标”。如果目标是复现客户端准星拾取，两个结论必须来自同一次统一拾取和比对。

## 核心设计

最终只保留一套公共 Raycast 核心和两个业务检测：

- `BlockRayCast`：处理放置、挖掘、方块交互及其几何目标比对。
- `EntityRayCast`：处理攻击和实体交互的几何目标比对。
- `Reach`：独立处理攻击距离和原有 reach 规则。
- `Hitboxes`：独立处理原有命中盒规则。

`EntityRayCast`、`Reach` 和 `Hitboxes` 可以同时读取同一个攻击动作，但必须分别维护输入、结果、VL、报警、取消和处罚。共享的只能是不可变的 Raycast 证据或动作快照，不能共享某个检测的 verdict 或违规状态。

## 公共命中对象

公共拾取器返回单次准星查询的命中对象：

```java
public sealed interface RaycastHit
        permits RaycastHit.Block, RaycastHit.Entity, RaycastHit.Miss,
                RaycastHit.Ambiguous {

    record Block(
            Vector3i position,
            BlockFace face,
            Vector3d hitPoint,
            double distance,
            int stateId,
            boolean inside
    ) implements RaycastHit {}

    record Entity(
            int entityId,
            Vector3d hitPoint,
            double distance
    ) implements RaycastHit {}

    record Miss() implements RaycastHit {}

    record Ambiguous(
            List<RaycastHit> candidates,
            Set<RaycastCompleteness> incomplete
    ) implements RaycastHit {}
}
```

字段要求：

- `Block.position` 是被准星选中的方块 owner 坐标，不是放置后的新方块坐标。
- `Block.face` 是交点对应的方块面。
- `Block.hitPoint` 是世界坐标交点。
- `Block.distance` 使用当前动作的射线参数计算，不重新从可变玩家位置推导。
- `Block.stateId` 是动作快照内的方块状态。
- `Block.inside` 表示射线起点位于目标内部或 profile 定义的内部状态。
- `Entity.entityId` 是补偿实体 ID；实体候选存在插值时，证据中还应保存实际使用的 movement box 来源。
- `Miss` 只能在查询完整且没有候选命中时返回。
- `Ambiguous` 用于可能存在多个合法目标、目标优先级无法确定或输入不完整的情况，不能隐式退化为 `Miss`。

## 统一比对结果

拾取结果和动作预期目标分开处理。拾取器回答“准星可能选中了什么”，比对器回答“准星是否满足这个动作”。

```java
public enum RaycastResult {
    MATCH,
    WRONG_FACE,
    OCCLUDED,
    WRONG_TARGET,
    OUT_OF_RANGE,
    MISS,
    UNKNOWN
}
```

比对器必须保留原因证据，而不是只返回第一个失败原因。建议内部返回不可变诊断对象：

```java
public record RaycastDecision(
        RaycastResult result,
        List<RaycastHit> candidates,
        Set<RaycastCompleteness> incomplete,
        boolean possibleMatch,
        String profile
) {}
```

公共入口：

```java
RaycastHit pick(PlayerData player);

RaycastDecision matchBlock(PlayerData player, Vector3i position, BlockFace face);

RaycastDecision matchBlock(PlayerData player, Vector3i position);

RaycastDecision matchEntity(PlayerData player, int entityId);
```

检测不再知道眼高有多少种、哪些 tick 需要重放或如何展开 `0.03`。这些逻辑全部由 `RaycastContext` 和候选合并器处理。

## 候选生成与合并

一次动作创建一个不可变 `RaycastContext`，至少包含：

- client version、server version、Via/协议转换模式；
- action type：block pick、place、break、block use、bucket、entity attack、entity interact；
- packet receive ordinal、tick/transaction 关联和 movement frame；
- 接收时的 origin、eye height、yaw、pitch、trig/math mode；
- 合法的历史朝向和动作消费时序；
- 位置候选或其保守包络；
- hand、held item、流体和 inside-block 选项；
- selection snapshot 或已冻结的 state/shape 数据；
- entity movement box 候选及其完整性状态。

候选合并规则：

1. 只要一个完整候选能命中预期目标、无遮挡且面正确，整体不能判为失败。
2. 只要有候选可能命中，但候选集合或选择顺序不完整，返回 `UNKNOWN` 或 `possibleMatch=true`。
3. 只有所有合法候选都已完成，并且都无法命中预期目标，才允许返回确定失败。
4. 不同候选分别得到 `WRONG_FACE`、`OCCLUDED`、`WRONG_TARGET` 等原因时，保留全部证据；处罚层只使用完整候选能够共同证明的结论。
5. 缺少客户端 profile、世界 state、shape bounds、实体 movement box 或动作时序时，不能把缺失数据当作没有目标。

## 统一准星拾取

`Raycast.pick(player)` 按当前动作 profile 生成 block 和 entity 候选，并按照该版本客户端的选择规则决定结果。

拾取流程：

1. 由 `RaycastContext` 生成所有合法 origin/look/range 候选。
2. 在一个 `CompensatedWorld.withSelectionSnapshot()` 作用域中读取 state 和 shape。
3. 使用 `BlockTraversal` 按 profile 规定的 DDA 顺序收集可能覆盖射线的 owner block。
4. 使用 `RaySegment` 求交，保留交点、面、距离和 tie 信息。
5. 收集实体 movement box 候选，过滤不可交互实体和动作不允许的目标。
6. 处理 block/entity 之间的遮挡、最近距离、相等距离和版本化优先级。
7. 只在选择顺序和候选集合完整时返回确定的 `Block`、`Entity` 或 `Miss`；否则返回 `Ambiguous`。

不能在共享核心中固定“永远取全局最近交点”。客户端可能按 owner cell 的 DDA 顺序、shape 顺序或动作 profile 选择目标。跨 owner 的形状必须同时保留 owner 坐标和遍历顺序。

## 目标比对

### 方块

`matchBlock(player, position, face)` 用于放置和需要点击面的方块交互：

- 命中目标坐标且交点面等于动作声明面，返回 `MATCH`。
- 命中目标坐标但面不一致，只有在所有完整候选都如此时才返回 `WRONG_FACE`。
- 目标之前存在确定阻挡方块，且所有完整候选都被阻挡，返回 `OCCLUDED`。
- 命中其他方块或目标不在动作允许范围内，返回 `WRONG_TARGET` 或 `OUT_OF_RANGE`。
- 目标 shape、邻居依赖或世界快照不完整，返回 `UNKNOWN`。

`matchBlock(player, position)` 用于挖掘等不声明点击面的动作。挖掘不得套用放置的 face 规则，但仍使用动作对应的目标 shape、遮挡和距离 profile。

### 实体

`matchEntity(player, entityId)` 用于攻击和实体交互：

- 使用目标实体完整的 movement box 候选和交互边界。
- entity 候选不完整时不能返回确定 `MISS` 或 `WRONG_TARGET`。
- 实体前方存在确定 block blocker 时返回 `OCCLUDED`。
- 攻击的 range、目标盒扩张和插值规则由 `EntityRayCast` profile 提供；`Reach` 和 `Hitboxes` 继续使用自己的规则。
- `INTERACT_AT` 的点击坐标仍可由协议检查单独验证，但不能再维护一套独立的实体可见性几何算法。

## `0.03` 和位置不确定性

`0.03` 是位置和包时序不确定性，不是统一的命中 epsilon。它必须在 `RaycastContext` 内处理，检测调用方不直接展开。

候选来源包括：

- `player.getPossibleEyeHeights()`；
- movement frame 和动作接收时的位置；
- `player.getMovementThreshold()`；
- `didLastMovementIncludePosition`；
- `canSkipTicks()`；
- duplicate movement packet 的归一化结果；
- vehicle、teleport、跳 tick 和协议转换状态；
- 当前及合法历史 yaw/pitch；
- 实体插值 movement boxes。

对连续位置空间，不能只测试中心点和八个角：

- 目标 shape 向外扩张只能证明“可能命中”，不能证明精确交点。
- 遮挡 shape 向内收缩只能用于证明“所有候选都被挡住”的充分条件。
- 包络与目标相交时，至少返回 `possibleMatch` 或 `UNKNOWN`。
- 位置、眼高、朝向和动作时序的不确定性必须分别合并，不能只扩张目标方块盒。
- 只有候选全集完整且所有候选都失败，才允许产生确定 miss。

如果实际客户端状态超出当前模型，结果必须是 `UNKNOWN`，而不是扩大某个 epsilon 后继续判定。

## 遮挡检测

遮挡是统一拾取的一部分，不再由 `InteractVisibilityUtil` 通过中心射线和邻居路径单独判断。

遮挡查询必须：

- 使用动作 profile 规定的 selection、interaction 或 movement shape；
- 保留方块 owner、shape 外延和 DDA rank；
- 处理起点在方块内部、目标在 shape 内部、流体和可穿透方块；
- 在目标与 blocker 的交点顺序存在浮点、shape 外延或 0.03 候选争议时返回 `UNKNOWN`/possible；
- 不把未加载区块、缺失 section 或 `getBlock()` 的 air fallback 当作确定无遮挡。

完成统一实现并验证后，以下逻辑删除：

- `InteractVisibilityUtil`；
- `walkBlockNeighbors()`；
- `walkEntityNeighbors()`；
- `canPassThrough()`；
- `canPassThroughWorkAround()`；
- `RichAxisData`；
- 旧的中心射线和邻居搜索补丁。

## 建议的核心类

```text
raycast/
├── Raycast.java             统一拾取与目标比对入口
├── RaycastHit.java          单次射线命中对象
├── RaycastResult.java       比对结果枚举
├── RaycastDecision.java     结果、候选和完整性证据
├── RaycastContext.java      动作快照与候选生成
├── RaycastProfile.java      版本和动作语义
├── RaycastCompleteness.java 不完整原因
├── RaySegment.java          线段和 shape 求交
└── BlockTraversal.java      DDA owner 遍历
```

形状和世界数据继续由以下现有模块提供：

- `HitboxData`、`CollisionData` 和动态 shape factory；
- `CompensatedWorld`；
- `PacketEntity` 和 movement interpolation 数据；
- `BlockFace`、state snapshot 和流体状态。

`RotationRaycast` 和 `CrosshairPicker` 的职责合并到 `Raycast`、`RaycastContext` 和 `RaycastDecision`。`WorldRayTrace` 先作为兼容 adapter 逐调用点迁移，最终删除其中重复的拾取和 DDA 实现；`RaySegment` 与 `BlockTraversal` 保留并成为唯一几何基础。

## 检测层职责

### `BlockRayCast`

只负责：

- 根据动作类型调用 `matchBlock`；
- 解释 `MATCH`、确定失败和 `UNKNOWN`；
- 维护方块检测自己的 buffer、VL、警告和取消语义；
- 区分接收阶段可以取消的包与 post 阶段只能记录的结果。

示例：

```java
RaycastDecision result = raycast.matchBlock(player, place.position(), place.face());
if (result.result() == RaycastResult.WRONG_FACE
        || result.result() == RaycastResult.OCCLUDED
        || result.result() == RaycastResult.WRONG_TARGET) {
    flagAndAlert(result);
}
```

`UNKNOWN`、possible match 和未完成候选不处罚、不取消、不改变 buffer。

### `EntityRayCast`

只负责：

- 调用 `matchEntity`；
- 解释实体命中、遮挡、交互范围和目标错误；
- 维护自己的 VL、报警和取消语义。

### `Reach` / `Hitboxes`

继续独立运行：

- `Reach` 保留原有距离边界、look 候选、攻击快照和处罚；
- `Hitboxes` 保留原有目标盒、命中盒和处罚；
- 二者可以复用同一次 Raycast 几何证据，但不复用对方 verdict、VL 或取消结果；
- `EntityRayCast`、`Reach`、`Hitboxes` 同时检测同一攻击是允许的，结果独立。

## 应删除的重复检测

完成新核心并逐调用点验证后，删除：

| 代码 | 处理 |
| --- | --- |
| `InteractVisibilityUtil` | 由统一拾取中的遮挡查询替代 |
| `RotationRaycast` | 合并到 `RaycastContext` 和 `Raycast` |
| `CrosshairPicker` | 合并到统一拾取入口 |
| 旧 `WorldRayTrace` 重复实现 | 迁移调用点后删除重复路径，保留必要兼容 adapter 直到迁移完成 |
| `FarPlace`、`PositionPlace`、`RotationPlace` | 几何职责迁移到 `BlockRayCast` |
| `FarBreak`、`PositionBreakA`、`RotationBreak` | 几何职责迁移到 `BlockRayCast` |
| `InteractA`、`InteractB`、`InteractC` | 几何职责迁移到 `BlockRayCast`/`EntityRayCast` |
| `walkBlockNeighbors()`、`walkEntityNeighbors()` | 由 DDA 和统一遮挡查询替代 |
| `canPassThrough*`、`RichAxisData` | 由 profile 和统一 shape/遮挡策略替代 |

仍需保留的非几何协议检查、包序列检查和 `MultiInteractA/B` 不因本次重构删除。

## 处罚和 fail-open 规则

以下结果不允许直接处罚：

- `UNKNOWN`；
- `POSSIBLE_HIT` 或 `possibleMatch=true`；
- 世界读取不完整；
- shape bounds 未知；
- 实体 movement box 不完整；
- 客户端版本或协议转换 profile 未验证；
- 动作消费 tick 无法恢复；
- 候选集合超过安全预算。

这些状态不取消当前包、不增加违规、不减少违规、不写入确定的预测方块，也不制造确定的 Reach/Hitboxes miss 样本。

只有完整候选集合共同证明的确定失败，才允许增加 buffer 或触发处罚。确定命中可以按现有规则衰减对应检测 buffer，但不能影响其他检测的 VL。

## 时序和快照

动作必须在接收阶段冻结必要输入：

- packet identity 和 receive ordinal；
- origin、eye height、yaw、pitch 和 trig mode；
- movement frame、位置报告和 duplicate normalization 状态；
- hand、held item、动作目标和 face；
- 能立即读取的 world state、shape 和 entity candidates。

`CompensatedWorld.withSelectionSnapshot()` 不是可长期保存的 world snapshot。不能只保存一个 snapshot ID，等 post 阶段从变化后的 `PlayerData` 重跑。无法恢复动作发生时的 world 或 shape 时，必须把结果标成 `UNKNOWN`。

接收阶段仍可取消原始包；post flying/tick-end 阶段只能记录违规或影响后续动作，不能描述成取消已经处理的原始包。

## 性能设计

统一不等于每次都完整枚举全部位置。性能优化应放在核心内部：

- 每个动作只创建一次 `RaycastContext`；
- 同一动作共享不可变 block/entity 候选和交点证据；
- 使用复用的 `RaySegment.Scratch`、候选数组和 DDA 临时结构；
- 对动态 shape 第一版不做跨动作缓存；
- 静态 shape 只有在缓存 key 覆盖版本、state properties、坐标 offset、held item、邻居状态和 target mode 后才允许缓存；
- 查询预算超过上限时返回 `UNKNOWN`，不能为了性能截断后返回确定 miss；
- 通过 broadphase、owner bounds 和已验证的 DDA rank 减少 shape 求交数量；
- 以真实回放测量耗时、分配、未知率和候选数量后再增加缓存。

## 迁移阶段

1. **源码审计**：列出所有 `WorldRayTrace`、`InteractVisibilityUtil`、`RotationRaycast`、`CrosshairPicker`、`Reach` 和 `Hitboxes` 调用点，确认每个调用的动作语义、range、shape 和副作用。
2. **定义结果类型**：先实现 `RaycastHit`、`RaycastResult`、`RaycastDecision`、`RaycastCompleteness` 和不可变 `RaycastContext`。
3. **合并几何核心**：统一 `RaySegment`、shape 求交和 `BlockTraversal`，固定面 tie-break、边界 epsilon 和 DDA 轴顺序。
4. **实现 block picker**：覆盖 selection shape、交互 shape、流体、owner 外形状、遮挡和 face。
5. **实现 entity picker**：覆盖 movement box 候选、插值、实体过滤、block/entity 遮挡和优先级。
6. **实现 `matchBlock` / `matchEntity`**：将眼高、位置、朝向、`0.03` 和版本候选统一合并。
7. **迁移调用点**：先迁移 `BlockRayCast` 和 `EntityRayCast`，再把 `Reach`/`Hitboxes` 接入共享不可变证据；不改变它们的处罚身份。
8. **删除重复代码**：完成 shadow 对照和行为验证后，删除旧 Interact、Rotation、邻居搜索及重复 `WorldRayTrace` 路径。
9. **启用确定处罚**：只有通过对应 client/server/action profile 对照的组合，才允许把确定失败用于 buffer、取消和处罚。

## 必须验证的行为

### 几何

- 六个面、棱、角、负坐标、整数边界和零长度射线；
- 起点在方块或实体内部；
- 复合 shape、跨 owner shape、连接方块和动态 shape；
- DDA 轴 tie、shape face tie、端点 epsilon 和最近交点；
- block/entity 同时存在时的选择顺序；
- 流体、可穿透方块和 inside-block 规则。

### 不确定性

- 多眼高、当前/历史朝向和合法消费 tick；
- `didLastMovementIncludePosition`、`canSkipTicks`、`0.03` 和 `0.0002` cohort；
- duplicate packet、vehicle、teleport、协议转换和实体插值；
- 未加载区块、pending column、缺 section、world replacement 和未知 shape bounds；
- 候选预算耗尽时返回 `UNKNOWN`。

### 检测交互

- `BlockRayCast` 与 `EntityRayCast` 不重复处罚同一几何事实；
- `EntityRayCast`、`Reach`、`Hitboxes` 同一攻击可以独立得出结果；
- `UNKNOWN`/possible 不取消、不改变 buffer、不写确定预测状态；
- Reach/Hitboxes 的原有结论和处罚身份不被 EntityRayCast 改写；
- 接收阶段和 post 阶段的取消语义正确；
- 快速转头、攻击时序和位置补偿不会把合法候选误判为确定 miss。

## 预期影响和限制

统一准星拾取会改变旧 Interact 的行为：过去只要存在某条邻居可见路径就可能放行；新系统要求存在合法动作候选能够实际选中目标。快速转头、边界形状、位置包络和动作时序如果没有完整建模，取消率可能上升，因此必须先以 `UNKNOWN`/possible fail-open 运行并进行回放对照。

统一系统也可能降低边界场景的检测覆盖，因为连续位置空间、未验证版本和不可恢复世界快照不能安全地返回确定失败。这个代价是换取精度和可维护性的必要条件，不能通过保留旧邻居补丁来规避。
