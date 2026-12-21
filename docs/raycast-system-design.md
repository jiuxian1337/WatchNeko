# Raycast 系统施工方案

## 目标与保证边界

目标结构只有两个通用射线检测：`BlockRayCast` 处理放置、挖掘和方块交互的几何检测，`EntityRayCast` 处理攻击和实体交互的几何检测。它们共享射线、形状求交、遮挡查询和不完整性处理，但按客户端版本与动作类型应用不同 profile。被两者覆盖的旧几何 Check 在职责迁移并验证后删除。原版 `Reach/Hitboxes` 按用户要求保留为独立检测，并与 `EntityRayCast` 同时运行。

放置预测、`WorldRayTrace` 的非检测调用和其它直接几何消费者可以复用 raycast 核心，但不因此新增独立 Check，也不都改成相同的 target-selection 语义。

“不会误判”在这里指：当 Grim 提供的世界快照、实体候选、动作时序和客户端版本模型覆盖了真实客户端可能状态时，系统不把一个合法可能性判为确定无命中。它不能无条件保证所有版本都与原版完全一致：当前仓库没有每个客户端版本的原版拾取实现，也没有完整表示玩家 0.03 位置不确定性、所有可能输入时序和所有动态碰撞形状。施工时若任一输入不完整，结果必须是 `UNKNOWN` 或 `POSSIBLE_HIT`，调用方不得据此处罚。这会降低检测率，但这是“无误报”承诺成立所需的边界。

本方案的源码锚点：

| 文件 | 本方案核对的实现 |
| --- | --- |
| `common/.../checks/impl/interact/BlockRayCast.java` | 方块放置、交互和挖掘的统一入口、buffer 和前后置回调 |
| `common/.../utils/nmsutil/raycast/RotationRaycast.java` | 接收时的方块射线快照与结果合并 |
| `common/.../utils/nmsutil/WorldRayTrace.java`、`Ray.java`、`ReachUtils.java` | DDA、shape 求交、look 向量和边界数值行为 |
| `common/.../utils/nmsutil/InteractVisibilityUtil.java` | 方块/实体 visibility 的 neighbor walk 和 legacy/unified shape 选择 |
| `common/.../events/packets/CheckManagerListener.java`、`common/.../utils/data/BlockPlaceSnapshot.java` | 包接收、队列重放、flying 顺序和 snapshot 字段 |
| `common/.../predictionengine/MovementFrame.java`、`MovementSimulation.java`、`PointThreeEstimator.java` | 当前保存的 movement frame、结果与 0.03 速度/tick 候选 |
| `common/.../predictionengine/MovementBlockShapes.java`、`common/.../utils/collisions/HitboxData.java`、`CollisionData.java` | selection/interaction/movement shapes、动态工厂和 fallback |
| `common/.../utils/collisions/datatypes/OffsetCollisionBox.java`、`common/.../utils/collisions/blocks/connecting/` | 方块偏移与连接形状 |
| `common/.../checks/impl/combat/Reach.java`、`AimTrajectorySampler.java`、`common/.../utils/anticheat/update/BlockPlace.java` | 直接交点消费者、攻击 snapshot、瞄准样本和点击坐标预测 |
| `common/.../utils/data/packetentity/PacketEntity.java`、`ReachInterpolationData.java` | 实体 movement-box 候选及完整性信号 |

## 实现进度

**当前实现已经删除 `RotationPlace`、`RotationBreak` 及其对应的旧几何 Check。** `BlockRayCast` 负责这些职责的统一入口；`RotationRaycast` 仍受 `RaycastContext.Profile.incomplete()` 的能力门控，未验证的版本、shape 和时序只产生 `UNKNOWN` 或 `POSSIBLE_HIT`，因此不会因为未验证的旋转结果处罚。旧整方块算法仅用于 shadow log 对照。

- **动作判定**：`RotationRaycast.capture()` 在收包时按眼高、朝向生成射线，按 selection shape 一次扫描记录最近方块和目标交点。`BlockRayCast` 对放置核对被点击的 `position` 和 `face`，对挖掘核对位置。其他方块交点更近才算遮挡；等距保留并列候选。动作保存版本、协议转换模式、动作类型、包顺序、tick、旋转序号、事务、位置报告及姿态相关标记、数学模式、射线、手持方块类型、目标、面、序号和接收结论。
- **队列重放**：`BlockPlaceSnapshot` 和 `BlockBreak` 携带接收结果。重放不能还原原动作世界，当前将接收结论与 `UNKNOWN` 合并，profile 改变时直接返回 `UNKNOWN`。即使将来验证了版本，仍要解决重放的世界和时间关联，才能在 post 回调产生确定结论。
- **诊断**：启动参数 `-Dwatchneko.raycast-shadow-log=true` 开启新旧对照，默认关闭。日志按动作记录接收和重放的 frame、读取失败原因及 `HIT`、`OCCLUDED`、`WRONG_FACE`、`SHAPE_MISS`、`OUTSIDE_SCAN`、`TIE`、`INCOMPLETE` 数量。重放仅在开启日志时重新采样，并标记 `WORLD_SNAPSHOT_INCOMPLETE`。日志开关不改变判定。
- **几何与世界读取**：`RaySegment` 支持复合 AABB、并列面和可复用的 `Scratch`。`BlockTraversal.visitHalo()` 从暂定的最大外延 0.5 格推导一格邻域，起点扫描 27 个方块，每跨一轴只扫新增的 9 个。每条射线上限 2048 个位置，超限返回 `QUERY_BUDGET_EXHAUSTED`。`withRayRead()` 跟踪目标及形状工厂经 `getBlock()` 读取的邻居，复用已检查的区块分段。缺区块或分段、待确认的列或方块、世界替换、分段读取异常都会使本次读取不完整。
- **公共拾取**：`CrosshairPicker.pick()` 对单个眼位和朝向分别按方块、实体交互距离收集候选。方块包含坐标、状态 ID、交点和面；实体包含 ID、类型、移动盒索引和交点。实体盒预算为 2048。版本选择顺序、跨类型遮挡和时序尚未验证，当前入口始终返回 `AmbiguousTarget`，候选列表可为空，不能据此断定准星目标。
- **放置预测**：普通放置、倒桶、装桶和睡莲已改用 `WorldRayTrace.PickProfile`，仍走兼容 DDA、原流体规则及距离。`BlockHitResult` 区分已知 miss 与世界读取失败；`BlockPlace` 保存 `predictionUnknown`。未知时不写入确定的预测方块，桶和睡莲也不修改预测世界或物品，依赖这次预测的后续逻辑应放行，直到收到权威更新。
- **其他检测**：旧 `InteractA/B/C`、`FarPlace`、`PositionPlace`、`RotationPlace`、`FarBreak`、`PositionBreakA` 和 `RotationBreak` 已从代码和注册表删除。方块几何由 `BlockRayCast` 记分，实体射线由 `EntityRayCast` 记分；`MultiInteractA/B` 仍负责同 tick 多实体交互的包序列约束。`Reach` 和 `Hitboxes` 在攻击包接收时分别保存自己的快照并独立结算；实体候选不完整时各自按原有策略跳过几何判定。`AimTrajectorySampler` 将移动候选缺失标为 `INCOMPLETE_MOVEMENT`，排除该样本。

本地 `:common:test` 已通过，覆盖线段求交、邻域并集、面和棱角、遮挡、半砖空隙、跨格形状、并列命中、预算、Reach 插值、拾取候选和未知预测传播。测试目录不随发布提交。尚无完整客户端回放和性能实测，不能据此认定与原版等价或耗时更低。

## 当前实现与必须保留的语义

### `RotationPlace` / `RotationBreak` 原始行为

- 原始检查只对目标方块的完整 1×1×1 立方体调用 `ReachUtils.calculateIntercept`，不查询目标方块的 selection shape，也不检查中间遮挡方块。影子判定已改为对目标和前方遮挡方块求 selection shape 交点。
- 两者枚举 `getPossibleEyeHeights()`。1.7 只取当前 yaw/pitch；1.8 起还取上一 yaw 与当前 pitch；1.9 起再取上一 yaw/pitch。
- 两者只在眼睛位置盒与完整目标立方体相交时直接放行，并用 `getMovementThreshold()` 扩大眼位盒。`PlayerData.getMovementThreshold()` 在 1.18.2 前为 0.03，之后为 0.0002。
- 检查在动作包到达时和相关 flying 包之后运行，带 `flagBuffer`，且可以取消后续动作。`RotationPlace` 对 scaffolding、spectator、vehicle 直接跳过；`RotationBreak` 对 spectator、vehicle、`CANCELLED_DIGGING` 跳过。这些例外属于检查策略，应由调用方处理。

因此，把二者改成“对一次标准射线查目标选择形状”会同时改变形状、遮挡、朝向候选和缓冲语义，不能视作纯性能重构。分阶段时应先保持当前检查政策，再单独决定是否改变违规定义。

### `WorldRayTrace`

- `getNearestBlockHitResult()` 的兼容路径从玩家眼位和朝向生成有限线段，与 `traverseBlocks()` 共同调用 `BlockTraversal.first()`。
- 距离在旧客户端物品使用路径为 5；其他路径读取玩家的 `BLOCK_INTERACTION_RANGE` 属性。
- `MovementBlockShapes.selection()` 根据玩家、手持物、客户端版本、方块状态和方块坐标生成 selection shape。`MovementBlockShapes.interaction()` 则调用 `HitboxData` 的 `isTargetBlock=true` 分支，两者不能默认视为同一形状。可选地还会把水/岩浆源作为可命中流体处理；旧版本还有特定流体过滤。
- `traverseBlocks()` 是 DDA。它按遍历到的方块 owner cell 调用 predicate，并在第一个返回命中的 cell 停止；它不是把所有方块形状交点全局排序后取最近者。DDA 的轴相等时有固定分支顺序，这也是边界行为的一部分。
- `HitData` 返回 owner 方块坐标、命中点、面和状态。跨越边界的 shape 可能在它自己的 owner cell 被检查时命中；全局最近交点重排可能改变原有结果。
- `WorldRayTrace` 的调用方包括普通放置、交互方块处理、桶/雪桶/睡莲处理，以及 `ConsumesBlockPlace` 的钟类点击高度逻辑。迁移必须逐个验证行为，不能只检查反作弊结果。

### `InteractVisibilityUtil`

当前实现先测试中心射线，再沿邻居方向做最多 30 步的候选搜索；忽略眼睛所在 cell 和目标内部的遮挡，并在 unified movement 模式使用 selection shape、legacy 模式使用 movement collision box。实体可见性接收的是目标盒，并测试目标中心及邻居路径。`BlockRayCast` 和 `EntityRayCast` 复用该三态结果；旧 `InteractA/B/C` 几何入口已删除。

将其直接改成普通 DDA 最近命中会改变邻居搜索、边缘交互和碰撞形状语义，可能导致交互包误取消。迁移时应把需要保留的 visibility 语义整合进 `EntityRayCast` 的动作 profile；不能让旧 Interact 检测和新 Check 对同一射线重复判定、重复记分或重复取消。

当前 API 返回 `VISIBLE/OCCLUDED/UNKNOWN`。世界读取不完整、眼高候选为空或 neighbor walk 达到 30 步而仍有下一步时返回 `UNKNOWN`；迁移前 `InteractA/B/C` 对 `UNKNOWN` 跳过本次判定，不改变违规值。迁移后由 `EntityRayCast` 按相同完整性边界处理未知结果。遮挡路径使用共享线段求交原语，但 visibility 的完整行为对照仍需覆盖 legacy/unified shape、edge workaround 与步数边界。

### 其他直接几何调用

以下调用已共用线段求交，仍各自决定输入、范围和结果处理：

- `BlockPlace.getClickedLocation()` 已迁移线段求交 primitive；它仍用目标整方块和 `ReachUtils.getLook()` 计算相对点击坐标，调用距离为 `BLOCK_INTERACTION_RANGE + 3`。结果会进入放置状态预测。改成有限的普通 pick range 或选择形状会改变方块朝向/状态预测。
- `Reach` 已迁移线段求交 primitive；攻击包仍保存 `AttackSnapshot`，对实体盒、版本化 look 候选和 `ENTITY_INTERACTION_RANGE` 判定 reach/hitbox。旧客户端额外扩大目标盒，且点三不确定性扩大也只在特定 movement 条件下应用。
- `AimTrajectorySampler` 已迁移线段求交 primitive；仍用 `ReachUtils.getLook()` 和目标可移动 hitbox 检查射线是否可能命中。结果影响 AimY/AimZ 的样本资格。移动盒候选不完整时通过 `INCOMPLETE_MOVEMENT` 排除样本。
- `ReachUtils.getLook()` 也被移动预测、车辆/滑翔等预测、`AttackTargetGeometry` 和攻击录制使用。改变它的舍入或 trig 行为会影响非射线检查及云端记录特征。

这些调用应共用可验证的几何原语，但在语义 profile 完成前保留各自 range、扩张量、目标盒、时序和“不完整”处理。尤其不可为了统一 `Ray` 与 `getLook()` 而全局改变 `ReachUtils.getLook()`；可以让 raycast profile 引用经版本校验的实现，同时让其他消费者暂留原入口。

### 动作与预测时序

`CheckManagerListener.handleFlying()` 先更新上一朝向信息，再调用 `handleQueuedPlaces()` 和 `handleQueuedBreaks()`，之后才更新 `lastClaimedPosition` 并推进 movement prediction。队列重放时会暂时把 `player.x/y/z` 设为最后声明位置；旋转则通过“15 ms 内”启发式或旧客户端分支临时覆盖。`BlockPlaceSnapshot` 保存 packet、sneak 状态和接收时的 `RotationRaycast`。主要放置事件也会在非 flying 包路径立即处理。

这意味着事后从可变 `PlayerData` 读取状态容易错配动作。放置包在 `onBlockPlace` 时可以被当前事件取消；之后的 `onPostFlyingBlockPlace` 已在包进入队列后运行，不能撤销原包，只能记录违规或影响下一次动作。break 同理：原 digging 包在 `onBlockBreak` 后入队，之后 `onPostFlyingBlockBreak` 的 `BlockBreak.cancel()` 不能回到已结束的原始 `PacketReceiveEvent`。施工必须区分“动作接收时可取消”和“预测后仅能记分/影响后续包”，不能把 post callback 描述成取消当前包。

`CompensatedWorld.withSelectionSnapshot()` 也不是可长期保存的不可变 world snapshot。它临时打开 `readSelectionSnapshot`；`getBlock()` 只对 `selectionBeforePrediction` 中记录的当前预测 tick 方块返回预测前状态，而该 map 在 `endSelectionTick()` 清空。它没有提供任意 action-time revision 的读取句柄。因此新上下文不能只保存一个“snapshot id”并在之后重跑查询。必须在正确的 `withSelectionSnapshot()` 作用域中立即解析并冻结本 query 需要的 state/shape，或保留足够的 world-history 数据；如果动作对应的 tick 已过且状态不能还原，则结果为 `UNKNOWN`。

还有两个不同的生命周期要保留：block-place 在接收时先跑 `onBlockPlace`，合法包会被加入队列并在后续 flying 重放，再跑 `onPostFlyingBlockPlace`；block-break 对象在接收时创建并入 `queuedBreaks`，后续 flying 才跑 post 回调。攻击则由 `Reach` 在攻击包时固定 target/from/box/eye/range，等后续 flying 或 tick-end 再解析 look。单一“动作时快照”不能同时代表几何输入在所有阶段的语义：context 必须显式标注哪些字段是接收时冻结、哪些字段是 profile 规定的后续候选。

### 几何与不确定性现状

- `Ray.calculateDirection()` 将 `Math.toRadians(float)` 的 double 结果再 cast 成 float；`ReachUtils.getLook()` 使用 `GrimMath.radians()` 的 float 乘法，并对 1.12.2 及以前使用独立公式。两者都调用 `TrigHandler`，而 `TrigHandler.isVanillaMath` 会根据 movement residual 自适应翻转。两种角度转换路径可能产生舍入差，且 math mode 按玩家动态变化；延迟阶段不能读取后来变化的 mode 重算原动作方向。
- `ReachUtils.calculateIntercept()` 使用平面交点，边界包含关系是闭区间，且轴差的平方小于约 `1e-7` 时视为近似平行。迁移不得改变这些 epsilon 和 face tie-break。
- `HitboxData` 存在状态相关、邻居相关、版本相关、offset 和 dynamic shape。已确认仓库中有超出 owner 方块边界的例子，如 Pitcher Crop 下探、讲台上沿高于 1 格、带偏移形状及旧版连接方块。不能假设 shape 总在 `[0,1]^3`。
- `PacketEntity.appendMovementBoxes()` 可以报告候选盒不完整；实体可见性和实体命中遇到不完整集合时不能作出确定 miss。
- `MovementFrame` 保存接收边界的一份位置状态，但不保存完整 position candidate set；`MovementSimulation.Result` 也不提供适用于所有射线调用的完整候选集。现有 0.03 阈值是标量容忍量，不能自动证明真实位置候选集合已完整覆盖。
- 这里的“0.03”不是单一机制：`getMovementThreshold()` 给部分 reach/position 检查提供位置宽容；`PointThreeEstimator` / `PredictionEngine` 枚举的是速度和 tick skipping 可能性；`CheckManagerListener.isMojangStupid()` 在 1.17 到 1.20.x 还会按 0.03 距离识别 duplicate packet 并改写位置，在 1.21+ 则直接跳过该识别路径。三种状态不能合并成一个全局 `expand(0.03)`。射线要按动作实际经历的 packet normalization、位置来源和 skip tick 条件构造候选。
- `CompensatedWorld.withSelectionSnapshot()` 已用于方块射线和可见性查询。新查询应在同一快照作用域中取 state 与 shape，避免一次射线混用不同世界状态。
- `CompensatedWorld.getBlock()` 对未加载 chunk、缺失 section 会回退返回 air state；这个值不能用来证明 ray corridor 没有遮挡。`withRayRead()` 记录作用域内首次读取失败的原因，调用方检查该状态。世界高度外按已知空气处理。
- shape factory 还可能读取 ray corridor 外的邻居方块来决定连接形状。availability footprint 必须包含 factory 声明的全部邻居依赖；任一依赖 chunk 不可用时，不能把默认 air 导致的“未连接 shape”当成完整 shape。

## 建议架构

采用三层接口，避免共享几何代码时混淆客户端动作语义。

### 1. 射线输入快照

建立不可变的 `RaycastContext`（具体命名可按项目风格调整），每个动作只创建一次。至少绑定：

- `ClientVersion`、必要时的 server/protocol version 和对应的动作 profile；
- action type：crosshair pick、block use/place、bucket/use-item、break、entity attack、visibility；
- 接收序号/tick/transaction 标识和本动作需查询的 world state；如果查询延迟，必须明确该 state 可重建，不能只存一个不存在的 snapshot handle；
- 已按对应旧算法生成并冻结的完整 ray segment 候选（eye origin + direction + range）；如未冻结输入，则保存 trig mode/profile 并证明重放时所需状态未变化；
- hand/item/state 输入，以及该动作需要的流体、inside-block 等选项。

上下文不可引用稍后会被重写的 `player.x/y/z/xRot/yRot`。对队列动作，在入队时保存 packet identity、接收顺序、潜行/手持物等 action input，以及该 profile 所需的位姿候选。若 shape 查询必须等到重放时才能执行，要么将当时可用的完整 state/shape 与 candidate 一同冻结，要么证明重放时 `CompensatedWorld` 仍能还原对应世界状态；两者都做不到就标记 incomplete。只有无法准确确定真实消费 tick 时才保留多个合法 tick 候选。15 ms 规则可以作为现状兼容候选来源，不能当成客户端协议的确定事实。

建议把它放在 `utils.nmsutil.raycast`，并避免几何 core 直接读取 `PlayerData`。可施工的最小类型边界为：

- `RaycastContext`：不可变的 version/action/time/world association 和候选 origins/look directions/ranges；
- `RaycastProfile`：目标/遮挡 shape kind、range policy、DDA/tie ordering、流体与跨 block/entity 选择规则；
- `RaycastShapeProvider`：在 selection snapshot 内按 owner position/state/profile 解析 shape、owner-relative bounds 和 factory state dependency footprint；
- `RaycastEngine`：纯几何交点、DDA 和候选合并；
- `RaycastResult`：确定性/完整性状态 + `BlockTarget`、`EntityTarget`、`NoTarget` 或 `AmbiguousTarget`；
- `RaycastCompleteness`：不完整原因枚举，至少区分 unknown profile、unknown shape bounds、entity candidate incomplete、time/origin candidate incomplete、unloaded chunk/pending column/world replacement、world snapshot incomplete、query budget exhausted。

兼容 adapter 负责把旧 boolean 参数翻译成旧 profile；不要让新核心继续暴露 `sourcesHaveHitbox/fluidPlacement/itemUsePlacement` 这类组合 boolean。调用方也不能通过 `result.target()==null` 同时表达 miss 和 unknown。

context/result 只保存不可变值或副本：位置、方向、box、候选集合、state id/property snapshot。不要把 `PlayerData`、复用 scratch box、可变 `WrappedBlockState` 引用或正在变动的 entity 集合暴露给调用方，否则后续 block prediction 或 scratch-buffer 复用会改写已返回结果。

### 2. 共享几何核心

核心只负责无业务偏见的运算：

- 接收 input provider 已冻结的 segment，不自行读取 `PlayerData` 或决定角度/trig 算法；
- 线段与 AABB/复合 AABB 求交，返回参数 `t`、交点和所有可成立的面候选；
- DDA 遍历 cell，并把跨 owner cell 的 shape 扩展纳入候选 owner 收集；
- 记录 query 是否扫描完整、shape 是否可信、实体候选是否完整；
- 在一个 `withSelectionSnapshot()` 内对所需 state/shape 完成计算。
- 在把 `getBlock()` 返回的 air 当作真实空方块前，调用 `CompensatedWorld` 的 state-availability accessor 确认 owner cells 和 shape factory 声明的邻居依赖都可用，且没有 pending column replacement。

推荐内部保存 double 精度的 `t`（参数化线段 `[0,1]`），不要反复计算平方距离。输出 face tie-break 要单独定义 profile，沿用客户端规则或现有兼容规则，不用 HashMap/集合迭代次序决定结果。

`RaycastInputProvider`（或 adapter 内的等价逻辑）负责按现有 `Ray` / `ReachUtils.getLook()` 语义和动作时序生成候选。第一版保持两种 look 入口独立，只把生成后的线段交给同一个 core。只有按版本、角度输入和两种 `TrigHandler` mode 验证逐分量等价后，才能合并方向实现；不能以随机角度测试或“公式代数等价”作为证明。

### 3. 动作策略与结果

策略层定义范围、目标形状、流体、遮挡、DDA owner 顺序、实体优先级和版本行为。统一结果使用显式状态：

| 结果 | 含义 | RotationPlace/Break 的处理 |
| --- | --- | --- |
| `DEFINITE_HIT` | 所有与动作相关的合法候选均命中目标 | 作为命中 |
| `POSSIBLE_HIT` | 有命中候选，但候选不完整、结论不一致或存在并列命中 | 放行；保持缓冲不变 |
| `DEFINITE_MISS` | 所有候选、shape、时序均完整，且都不命中 | 才允许增加违规缓冲 |
| `UNKNOWN` | 缺少可靠命中证据，且数据不完整或无法确定选择顺序 | 放行；保持缓冲不变 |

对于存在多个 eye/look/tick 候选的检查，结果合并规则为：任何候选可能命中 => 至少 `POSSIBLE_HIT`；只有候选全集都完成且均 miss 才能是 `DEFINITE_MISS`。仅当所有候选都被可靠证明命中时才是 `DEFINITE_HIT`。这样可以防止把“一个采样射线 miss”误当成整个合法状态空间 miss。

以下为各消费者的目标处理规则。放置和桶预测仍走原兼容路径，尚未接入表中的未知状态传播：

| Consumer | 不确定结果的处理 |
| --- | --- |
| 违规检查 / packet cancellation | 不 flag、不 cancel 当前包、不改变 buffer；等待后续完整证据 |
| `InteractA/B/C` visibility | 不以不可见为由 cancel |
| block/entity picker API | 返回 `AmbiguousTarget`，不返回 `NoTarget` |
| block-place / bucket 本地预测 | 不猜 target/face、不写入确定的预测 block change；`BlockHitResult` 标记该 action 的 prediction unknown，桶和睡莲不执行预测物品或世界修改，后续依赖该预测世界状态的 checks 也必须 fail open，直到 server update/ack 重新建立权威 state |
| Reach/Aim 特征或样本资格 | 不把未知转成 reach violation、hitbox violation 或 miss 样本；将样本标为 excluded/unknown |

这会在短时间内降低依赖该次交互预测的检测覆盖，并可能触发额外的 server state reconciliation；它不会把猜错的本地 block state 当成后续检测的事实。若某调用方无法传播 prediction-unknown 标记，就不能在该调用点把新 API 的 unknown 当成普通空命中。

`CrosshairPicker` 的结果类型：

| Target | 必需字段 |
| --- | --- |
| `BlockTarget` | owner block position、hit point、face、state、shape/profile id |
| `EntityTarget` | entity id/type、hit point、候选 movement box id |
| `NoTarget` | 只有查询完整且该 profile 范围内确实没有交点时返回 |
| `AmbiguousTarget` | 可能目标集合或不完整原因；不能隐式退化成 `NoTarget` |

picker 先生成 block/entity 几何候选，再由动作 profile 决定哪一个胜出。block 与 entity 的遮挡、最近距离、相等距离、起点位于目标内、实体候选过滤和跨类型 tie-break 都必须由对应客户端版本的选择规则定义。不能在共享 core 里固定“永远最近的 t”，也不能把 `Reach` 的攻击检测当成 crosshair picker。若合法候选之间可能分别选中 block 和 entity，返回 `AmbiguousTarget`；有任何未完成的遮挡/实体候选查询，也不得返回确定 `NoTarget`。

## 具体调用策略

### `BlockRayCast` 的放置与挖掘策略

以下是同一个 `BlockRayCast` Check 内的放置与挖掘 profile，不是要继续保留的独立 Rotation 检测。放置必须检查目标形状、遮挡和点击面；只把旧整方块相交逻辑换成共享函数不足以提高精度。挖掘也要使用动作对应的目标形状、遮挡和版本规则，但不套用放置点击面的校验。

1. 把原检查的跳过条件和接收/重放时序迁入相应 profile。`BlockRayCast` 是单一 Check 身份，放置和挖掘共用其启用、豁免、VL、处罚及取消配置；profile 可以保留避免动作时序串扰所需的内部状态，但不能形成独立 Check 或独立处罚项。`UNKNOWN` / `POSSIBLE_HIT` 不处罚、不取消，也不改变违规状态。
2. 将眼位、朝向、动作时刻、客户端版本、补偿世界视图和动作包中的目标/面构造成 action context。候选必须覆盖当前代码容许的眼位与 look 时序分支，不能只挑一个“最可能”的值；去重时保留来源，供审计和回放。
3. 放置 profile 的目标是动作包声明的被点击方块（`BlockPlace.position`），不是新放置方块的位置。先按版本与方块状态求目标的真实交互/选择形状；不得用目标 full cube 代替非完整形状。只有版本 profile 证明动作使用完整方块时才可采用 full cube。
4. 对每个候选射线执行有序方块遍历。判断目标之前，查询射线路径中所有可能先命中的方块遮挡形状；若已知 blocker 在目标之前，则该候选不能证明目标命中。若 blocker 与目标的先后顺序受 0.03 包络、浮点边界、shape 外延或 DDA tie 影响，保留两种可能并返回 `POSSIBLE_HIT`；候选集、区块状态或 shape 不完整则为 `UNKNOWN`。空气、流体、可穿透/非阻挡方块是否遮挡由动作 profile 决定，不能简单按 `isBlocking()` 判断。
5. 放置 profile 必须保留交点 `BlockFace`，并与动作包声明的 `face` 一起校验。face 指向被点击方块的哪一侧；只有 profile 明确规定该版本/动作忽略或改写 face（例如 inside-block 语义）时才应用对应例外。交点落在棱、角或边界容差内时，若合法数值候选可能得到不同 face，应返回 `POSSIBLE_HIT`，不能任意选一个面。face 不匹配只有在所有完整合法候选都不匹配时才构成 miss。
6. 选中的状态必须联合考虑所有合法眼位/look 候选：只要一个完整候选可命中正确目标及正确面，不能判 miss；全部完整候选均被遮挡、命中其他方块、超距或面不匹配，才是 `DEFINITE_MISS`。任何候选未完成都不能将其他候选的 miss 汇总成确定 miss。
7. 挖掘 profile 使用破坏动作对应的目标形状、遮挡与包内目标坐标规则；不要复用放置 face 规则。玩家眼睛位于目标内部时，按目标客户端版本的原版行为处理，不要以无条件“命中”短路遮挡和目标状态核验。
8. 仅 `DEFINITE_MISS` 走现有 buffer 增长与警告路径。`DEFINITE_HIT` 沿现有命中路径衰减；`POSSIBLE_HIT` / `UNKNOWN` 不增减 buffer，避免不完整信息被当成合法或违规证据。违规日志记录 action id、profile、候选数、result 和不完整原因；正常路径不逐射线记日志。

实施时先以影子模式记录新旧结论和逐动作诊断，再按已验证的 client-version/action profile 启用 `BlockRayCast` 处罚。目标形状、遮挡和 face 校验是放置 profile 精度目标的一部分；未验证的 profile 必须保持 fail open，否则无法支持无误报结论。

### 方块 pick / use / place

- 保留原 `getNearestBlockHitResult()` 和 `traverseBlocks()` 作为兼容 adapter，先逐个迁移调用点。
- 几何层应区分 outline/selection shape、interaction shape、movement collision shape 和 visibility blocker shape。兼容 `WorldRayTrace` 时继续使用它当前的 selection shape；原版语义 profile 必须按具体版本/动作验证应使用 `selection()` 还是 `interaction()`，不能因 `MovementBlockShapes.interaction()` 已存在就全局替换。
- 桶/流体、旧版 item-use、lily pad 与 block placement 继续用自己的动作 profile，不用单个布尔组合长期表达语义。
- pick profile 按 DDA cell 遍历顺序返回第一个命中的 owner cell；同一 cell 内按 profile 的 shape/face tie-break 取结果。不能全局按所有 shape 的最近 `t` 重排，除非对应客户端版本的参考实现确实如此。
- 对 owner 外 shape：精确模式必须遵循该版本 vanilla traversal 的 owner 检查次序；保守不确定模式扩大 owner candidate 区域，并保留遍历 rank。候选集合不完整时返回 `UNKNOWN`。
- `BlockPlace` 的 `position/face/HitData`、`ConsumesBlockPlace`、开门/按钮等预测副作用必须在 adapter 迁移后与旧路径逐项比对。

### Entity attack / 玩家或实体命中

实体命中分为 crosshair picker、攻击 reach 验证和 visibility 三种策略；不要把 attack range 和 block interaction range 混用。实体策略要单独确定目标盒、legacy collision border、插值候选和遮挡规则。

- 只从 `appendMovementBoxes()` 取得完整候选集；其返回 false 时标记不完整。
- 对所有时间/运动盒求交，任何命中候选都不得产生 definite miss。
- 实体重叠或同距离 tie 的选择顺序按版本 profile 定义，不能由实体容器顺序隐式决定。
- `InteractB/C` 当前负责 visibility/cancel；迁移后由 `EntityRayCast` 接管对应几何判定和包取消职责，旧 B/C 几何类与注册删除。
- `Reach` 需要继续对全部允许的 look/eye/entity-box 候选取 reach 结论；几何命中 miss 与“超 reach”必须继续区分。攻击 snapshot 在 attack 包处理时捕获位置、target box、eye heights 和 range，之后在队列中等 look candidates；不能换成 replay 时的 mutable `PlayerData` 状态。
- entity 的 movement-box 完整性不等同于 `getPossibleCollisionBoxes()` 的合并包围盒完整性。后者适合宽松 broadphase，不能用其 miss 推出 `appendMovementBoxes()` 的精确候选全部 miss。

### Visibility

保持 `InteractVisibilityUtil` 作为独立策略层。将其中每次 `ReachUtils.calculateIntercept()` 替换为共享线段求交原语时，保留：

- 30 步上限和每个 neighbor 的方向筛选；
- eye cell、target cell、目标盒内部的跳过规则；
- unified selection shape / legacy movement collision shape 的选择；
- 目标中心和 edge/neighbor path 检查方式。

若 neighbor walk 因 30 步上限结束但仍有合法分支未穷尽，原 boolean 结果无法表达不完整。迁移时应扩展内部结果为 tri-state；由 `EntityRayCast` 接管的实体动作只有在确定被遮挡或不满足策略时才取消。不能把“搜索到上限未找到可见路径”自动解释为确定不可见。旧 Interact 几何检测在迁移后删除，避免同一动作被两套入口重复处理。

## 检测入口与处罚身份整合

目标结构是两个 raycast Check，并独立保留现有 Reach/Hitboxes 检测。当前代码已按该结构删除被 raycast 覆盖的旧几何 Check：

| Check | 覆盖职责 |
| --- | --- |
| `BlockRayCast` | 放置和挖掘的几何检测：距离、目标形状、可能眼位、face、朝向命中和方块遮挡 |
| `EntityRayCast` | 实体交互射线检测：攻击与实体 use 的目标命中、遮挡和交互范围 |
| `Reach` / `Hitboxes` | 保留当前原版 reach/hitbox 检测及其队列时序、目标盒扩张和处罚路径 |

`EntityRayCast` 与 `Reach`、`Hitboxes` 是相互独立的检测入口。它们可以读取同一个攻击包，但分别构造输入、执行判定、维护队列和 Check 状态；任一检测都不调用另一方来决定结果，也不因另一方已经 flag 而跳过。`EntityRayCast` 按实体射线 profile 判定目标、遮挡和交互范围；Reach/Hitboxes 保留各自原有的距离与命中盒判定、目标盒扩张、look 候选和处罚身份。当前 `EntityActionProcessor` 从共同的攻击事件入口分别调度三者。共享攻击快照只允许作为不可变输入复用，不共享 verdict、VL 或取消结果。

`BlockRayCast` 根据同一结果内部区分距离、位置不可行、瞄准/face 不匹配、遮挡和合法命中，但所有这些几何违规统一由 `BlockRayCast` 这一 Check 身份记分。原 FarPlace、PositionPlace、RotationPlace、FarBreak、PositionBreakA、RotationBreak 和 InteractA 的几何职责已迁入该 Check，旧类和注册已删除。`EntityRayCast` 承接 InteractB/C 的实体遮挡与交互几何规则，并额外对攻击运行实体射线判断；旧 InteractB/C 类和注册已删除。原因保留在诊断日志中，不再对应独立 VL 或处罚 Check。

不能由 raycast 替代的非几何检查继续独立存在，包括非法 cursor/face、动作顺序与计数、start/cancel/finish 状态机、挖掘速度和挥手、支撑方块历史、Scaffold 行为、packet order、Crash 和 GhostBlock。`FabricatedPlace` 可复用交点，但仍检查 cursor 范围；`AirLiquidPlace/Break` 继续使用 block history 和事务状态。它们不应因两个 raycast Check 的合并而被移除。

迁移删除范围以“被新 raycast 完整接管的几何职责”为准：

| 处理 | 现有入口 | 迁移后的处理 |
| --- | --- | --- |
| 已删除 | `FarPlace`、`PositionPlace`、`RotationPlace`、`InteractA`、`FarBreak`、`PositionBreakA`、`RotationBreak` | 几何规则由 `BlockRayCast` 统一记分；旧实现和注册已移除 |
| 已删除 | `InteractB`、`InteractC` | 实体 visibility/use 几何规则由 `EntityRayCast` 统一记分；旧实现和注册已移除 |
| 保留 | `PositionBreakB` | 它检测 abort/start 的 face 与目标切换序列，不是射线距离、目标形状或遮挡检测 |
| 保留 | `Reach`、`Hitboxes` | 继续独立于 `EntityRayCast` 运行，攻击时分别消费输入并各自做出判定 |
| 保留 | `WrongBreak`、`FabricatedPlace`、`AirLiquidPlace/Break` 及其它状态/顺序检查 | 继续负责非射线几何职责，不因名称中含 Place/Break 而删除 |

删除旧项时同步处理 `config/en.yml`、`config/zh.yml`、处罚配置及面向用户的配置说明；新 Check 使用明确的新键。旧配置键不再读取，也不提供静默 fallback。升级说明需列出旧项到新项的映射，并提醒管理员按新 Check 拆分或合并 enabled、豁免、取消阈值、alert/webhook/proxy 和处罚动作。无法无损映射的每 Check 独立阈值应明确采用的新默认值，避免不同安装的旧配置产生隐式处罚变化。

Break 按动作阶段处理：`START_DIGGING` 使用接收时的 eye/look 检查朝向；`FINISHED_DIGGING` 结合已保存的 start 状态和版本语义；`CANCELLED_DIGGING` 不因当前朝向变化触发旋转违规。几何判定统一记入 `BlockRayCast`，但原始动作序列检查仍由 `WrongBreak`、`PositionBreakB` 等负责。

### 违规判定与合并边界

一条动作快照可产生多类独立几何事实。处理器先分别计算证据，再把确定违规归到对应 raycast Check。不要用“第一个失败原因”短路全部判断：

| 事实 | 处理方式 |
| --- | --- |
| 方块距离下界已能证明超限 | `BlockRayCast` |
| 实体攻击超出距离，或完整候选未命中实体 | `EntityRayCast`、`Reach`、`Hitboxes` 三个检测入口各自独立判定 |
| 目标射线被更早方块挡住 | 方块动作由 `BlockRayCast` 判定；实体动作由 `EntityRayCast` 判定 |
| 至少一个完整合法候选命中 | 不因其他候选 miss 而处罚 |
| shape、world、时序或候选集合不完整 | 仅将依赖该证据的结论设为 `UNKNOWN` |

不完整的遮挡证据不能抹掉独立可证的距离违规；反之，一个合法候选命中也不能和另一个候选的 miss 拼成确定违规。攻击时 EntityRayCast、Reach 和 Hitboxes 同时计算，不以一方结论过滤另一方输入。三者的目标候选、目标扩张、距离边界和时序可能不同，因此允许出现一方命中、另一方 miss 或只有一方判定遮挡的结果；日志必须携带各自 profile 和结论，不能把它们合成一个 verdict。右键实体动作只由 EntityRayCast 检测。

### Check 身份、处罚与时序

这项收敛会改变配置和处罚身份。当前 Place、Break、Interact、Reach/Hitboxes 使用不同处罚组：Place/Break 默认 25 次 kick，Reach/Hitboxes 默认 10 次 kick，Interact 默认只有较低频率的 alert/webhook/proxy。原 FarPlace、PositionPlace、RotationPlace、InteractA、FarBreak、PositionBreakA、RotationBreak 的几何违规现在统一由 `BlockRayCast` 计分；旧 Check 类、注册和对应配置项已删除。InteractB/C 的实体射线违规归入 `EntityRayCast`，旧类、注册和对应配置项已删除。实体攻击会同时运行 `EntityRayCast`、Reach 和 Hitboxes；若多个检测各自判定违规，同一攻击可能分别增加各自 VL，并触发不同处罚组。配置迁移需把旧几何 Check 的 enabled、豁免、取消阈值和处罚设置映射到新 Check；当前代码不读取旧项。

Reach 与 Hitboxes 保留原身份和处罚组。EntityRayCast、Reach 和 Hitboxes 分别维护 verdict、VL、报警、队列和取消判断；同一攻击触发多项违规属于预期的独立结果，不做跨检测去重。部署时需评估处罚累积力度，并可分别关闭或豁免对应检测。各 Check 的 enabled、exempt、experimental、`nomodifypacket` 和 FlagEvent 取消语义由自身状态决定；各检测不可借用对方的开关状态或中间结果。

处理仍分接收阶段和后续 flying/tick-end 阶段。接收阶段冻结 packet、origin/look、range、目标和可取消引用；后续阶段补足合法 look 候选。只在原始包仍处于可取消的同步回调时取消该包；post 阶段不能撤销已经处理的原始动作。`EntityRayCast` 的遮挡判定若延后到 Reach 当前的队列结算阶段，必须用逐包 action ordinal 关联攻击，不能沿用 Reach 按 entity id 覆盖快照的 map，否则连续攻击会丢失遮挡样本。

### 非目标项与验证

迁移前后应验证 BlockRayCast、EntityRayCast、Reach 和 Hitboxes 按各自 Check 语义独立启用/禁用、豁免、禁止改包和响应 FlagEvent 取消；验证同一动作在每套检测内部不因 pre/post 重复 flag，EntityRayCast、Reach、Hitboxes 三条攻击路径各自不丢样本，违规原因诊断可读，原 Reach/Hitboxes 结论不变。还需验证三者可对同一攻击分别产生独立结果，并确认各自 VL 与处罚累积符合配置预期。配置迁移需覆盖旧 Place/Break/Interact 组，删除已由 raycast 接管的几何项，并明示统一后的处罚力度变化。

## 0.03 处理规范

0.03 描述的是客户端位置/包时序不确定性，需要与交互动作对应起来，不能作为命中结果的通用 epsilon。

1. 为每个 action 保存 packet receive ordinal、transaction/tick 关联、movement frame、rotation update 和 world snapshot 关联；保存动作发生时的 `didLastMovementIncludePosition`、`canSkipTicks()`、vehicle/teleport、duplicate packet rewrite 状态和 client/server version。
2. 对已报告且经 duplicate-normalization 的位置使用当时真正进入 check 的位置。对未报告位置不能仅凭当前 `player.x/y/z` 断言客户端 origin 相同；按 profile 枚举合法的 movement frame。若模型只能提供包络，就用包含候选的包络。
3. 0.03 包络扩张必须逐轴做保守超集。若已知集合是半径 0.03 的欧氏球，AABB 扩张 0.03 会包含该球；它会引入额外 possible 命中，但不能把 possible 改成 definite hit。若候选不止球内小位移（例如漏 tick 或车辆切换），由 profile 提供更大包络或标记 `UNKNOWN`。
4. 若只能拿到 radius/box 上界，求“是否可能命中”。包络碰到目标只产生 `POSSIBLE_HIT`，绝不能伪装成精确命中，也绝不能支持 miss 处罚。位置、look、眼高和动作时序的不确定性要分别合并，不能只扩目标方块盒而漏掉 segment 的 origin/方向变化。
5. 方块 owner 收集要考虑包络宽度和可扩张 shape 的 owner 外延。若全局最大外延未通过工厂审计，或某动态 shape 不能给出边界，结果为 `UNKNOWN`。
6. 旋转的不确定性与位置不确定性分开处理。仅枚举 `last/current` 角度并不等于覆盖两者间所有真实消费状态；只有版本时序模型能够证明候选完整时才允许 `DEFINITE_MISS`。
7. 浮点运算必须固定 trig、角度转换、段长、边界 epsilon 和 tie-break。保守容忍带只用于把边界争议提升到 possible/unknown，不能扩大确定 miss 的范围。

这使 0.03 附近的合法目标接触不会被判为确定 miss。代价是边界附近以及跳 tick 状态可能长期处于 possible/unknown，从而形成检测盲区。

## Shape owner 外延与完整性

不能在代码中未经证明地使用“形状最多超出 owner cell N 格”。在完成审计前，精确查询只支持能证明 owner 范围的形状；其他情况 `UNKNOWN`。

施工前应对下列来源逐项确认坐标空间与最大外延：

- `HitboxData` 中静态和 dynamic selection/interaction shape；
- `CollisionData` movement shape；
- `OffsetCollisionBox`、`DynamicCollisionBox`、`HexOffsetCollisionBox`；
- shape factory 是否返回已 offset 或未 offset 的局部坐标；
- 依赖相邻 block、客户端版本、手持物、`isTargetBlock`、服务端版本的分支；
- 流体 source 的额外命中体积。

已确认的外延：

| 来源 | 相对 owner 的已见范围 | 条件/影响 |
| --- | --- | --- |
| `HitboxData.PITCHER_CROP` | Y 最低 `-1/16` | 1.19.4 之后的 crop shape |
| `HitboxData.LECTERN_BLOCK` | Y 最高 `18/16` | selection/interaction box 有分段上沿 |
| `HitboxData.FROGSPAWN` | Y 最高 `1.5/16` | 1.18.2 之后，旧版本为空 |
| `CollisionData.FENCE_GATE`、`DynamicCollisionWall` | Y 最高 `1.5` | 关闭的栅栏门及墙的移动碰撞盒 |
| `CollisionData.LILYPAD` | 1.9 起 Y 最高 `1.5/16`，更早为 `0.015625` | 1.12.2 及以前乘船时为空 |
| `OffsetCollisionBox` | 通用保守 X/Z 位移上界 `±0.25` | 当前 `XZ_OFFSET_BLOCKSTATES` 含竹子、竹笋、红树胎生苗、小花、尖滴石；当前 `XYZ_OFFSET_BLOCKSTATES` 是空集合，不能把类中 `maxVerticalModelOffset=0.2` 当成当前实际垂直外延 |
| `PistonHeadCollision`（由 `CollisionData` 使用） | 沿活塞轴最多扩展/回缩 `4/16` | 同时依赖 client 与 server version、short piston 状态 |

按已核对的显式边界，完整包络 broadphase 可先按 owner-relative X/Z `[-0.25, 1.25]`、Y `[-0.25, 1.5]` 作为**待验证的上界候选**。它不是已证明的全仓库界限：启用前仍须遍历每个 `HitboxData`/`CollisionData` fallback 和 dynamic factory 的所有分支，检查表达式、连接状态、版本、short/extended piston 与 output offset，并用独立 property test 验证返回 shape 均包含在此范围内。发现任一超界时必须扩大界限或令该 profile incomplete；不能截断后继续判 miss。

每个 factory 应能声明“owner-relative bounds 已知”或“未知”。若采用保守候选 owner 枚举，应以当前查询使用的 shape bounds 形成 broadphase，而不是依赖未验证的全局常量。仍需检查可能被该 shape 覆盖的相邻 owner；不能只扫线段穿过的 cell。

owner 候选枚举有两个允许的执行方式：

1. **兼容 DDA**：只检查当前 `traverseBlocks()` 会访问的 owner cell，严格保留 axis tie 分支和 predicate 顺序。这只承诺复制当前 helper 的语义，不承诺等于所有版本 vanilla。
2. **完整包络查询**：用已审计的 profile/factory 最大 owner 外延扩展 segment 的 voxel AABB，再检查该范围内所有可能覆盖 segment 的 owner。每个候选仍带原 DDA rank；如果 profile 要求 nearest selection，则按该 profile 再应用 vanilla 排序。若最大外延未知、候选数超过预算或任何 owner state 无法读取，结果标为 incomplete，不能缩小范围后继续返回 `NoTarget`。

性能上限不能截断安全查询。可以给 query 设置 cell/shape 上限，但超过上限就必须返回 `UNKNOWN` 并记录低频指标；只有被证明不影响完整性的 broadphase pruning 才可以跳过候选。

当前 `visitHalo()` 利用 DDA 各轴单调前进的性质，只枚举相对上一格新增的邻域切片，无需去重集合。`firstCoverRank` 表示首次进入扫描邻域的步号，不等于原版检查该 owner 的顺序。用于确定判定前，必须验证外延上界和客户端遍历顺序。

## 对现有检测和行为的影响

| 受影响区域 | 可能变化 | 控制方式 |
| --- | --- | --- |
| 普通放置、门/按钮交互 | 命中方块/面不同会影响 `BlockPlace` 坐标、交互状态与副作用 | 兼容 adapter；逐调用点比较 `HitData`、消耗判断和状态变更 |
| 桶、粉雪桶、睡莲 | range、流体 source、目标面与 replace-clicked 语义不同 | 独立动作 profile；保留旧调用参数语义 |
| `ConsumesBlockPlace` | bell 点击高度等依赖 ray hit | 保持原 owner 顺序与面结果；检查调用方假设不能空值化 |
| `InteractA/B/C` | selection/movement shape、边缘路径、超限搜索影响 cancel | 已由 `BlockRayCast`/`EntityRayCast` 承接；legacy/unified 与未知结果仍按三态策略处理 |
| `Reach` / combat | entity movement box、range 和插值候选不同 | 独立实体策略；完整性 false 不判 miss |
| `BlockPlace.getClickedLocation()` | 点击坐标参与放置状态预测；range 额外延长 3 格 | 已保留整方块、原距离和 look profile；需用状态轨迹比对预测结果 |
| `AimTrajectorySampler` / AimY / AimZ | 目标候选和命中结果改变样本准入 | 排除移动候选不完整的样本；待按回放比对样本集合 |
| 移动预测 / `AttackTargetGeometry` / 录制 | 全局 look 算法变化会改变物理预测与分析特征 | 不全局改 `ReachUtils.getLook()`；用版本等价证据后再迁 |
| `PositionPlace/Break` 与移动预测 | 若误把 ray epsilon 混入 movement threshold，会改变运动容忍度 | Raycast uncertainty 不修改 `getMovementThreshold()` 或 movement solver |
| `CompensatedWorld` 与区块状态 | 延后查询可能读到新的 movement state；prediction-before state 只在当前 selection tick 保留 | 立即在正确作用域解析，或显式标记历史候选不可恢复 |
| place/break packet cancellation | post callback 运行时原始包已离开当前 receive event | 只在同步 receive callback 内取消当前包；post 结果只能影响后续动作 |
| scaffold / break 缓冲 | possible/unknown 若改变 buffer，可被利用降低检测或制造误报 | possible/unknown 不增不减；仅 definite hit 衰减、definite miss 增长 |
| 取消/重同步流程 | 新核心改变 result 可能改变 block ack/resync、预测 world 状态 | 放置预测继续使用兼容路径；逐动作比对 ack、重同步与预测状态 |
| 性能与分配 | 每次创建 context、候选列表、shape 列表可能比现状更慢 | 每动作复用小型 scratch buffer；不可跨线程共享；只有明确不变的 shape 可缓存 |

缓存 shape 时 key 必须覆盖 client version、state properties、坐标/offset seed、held item、target 标志、邻居状态和 unified/legacy 模式中该 factory 真正读取的字段。缓存错误可能造成跨方块串用形状。第一版不缓存动态 shape，只复用每次 query 的临时数组；测量证明热点后再加入有完整 key 的缓存。

## 版本与能力门控

仓库显式出现的版本分支包括 1.7/1.8、1.9、1.11、1.12.2、1.13、1.18.2、1.19、1.20.5、1.21/1.21.2，以及 PacketEvents 中更高版本常量。代码同时混用 client version 和 server version：两者控制不同逻辑，不得合并成单一 `version`。

实现 profile registry 时以 `(clientVersion, serverVersion, translatorMode, actionType)` 为 key；不能只按 client version 划分。先按仓库确有的分支建立 profile 边界：

| Profile family | 必须分别验证的源码边界 | 当前可以安全复用的仓库信息 |
| --- | --- | --- |
| 1.7–1.8 | legacy block placement/use packet、eye/look 时序、旧 entity border、1.8 朝向/属性行为 | `RotationPlace/Break` 与 `Reach` 已有 client-version 分支 |
| 1.9–1.12.2 | packet-per-tick 变化、旧 `getLook` 公式、旧 shape/连接块回退 | `ReachUtils.getLook()`、`canSkipTicks()`、`HitboxData`/`CollisionData` 已有边界 |
| 1.13–1.18.1 | state 带连接方向、selection shape 和流体规则变化、0.03 宽容 | shape 工厂和 `getMovementThreshold()` 已编码部分差异 |
| 1.18.2–1.20.4 | 0.0002 宽容、1.19+ block prediction/ack、item-use 旧 5 格范围 | listener 和 ray range 已有边界 |
| 1.20.5–1.20.x | 组件/属性、item-use range、交互包字段和 duplicate packet 输入 | listener、属性追踪和 client-version 分支已存在 |
| 1.21–1.21.1 | duplicate movement 处理改变，但 tick-end profile 尚未普遍成立 | `isMojangStupid()` 与 `supportsEndTick()` 分支可对照 |
| 1.21.2+ | client/server tick-end 能力与 Via 翻译组合 | `supportsEndTick()` 同时检查 client、server 或 translated tick end |
| 更高版本（含仓库常量 26.3） | 每次新 protocol 的 shape、attribute、pick/action 顺序 | 当前仓库出现相关 movement/server 分支，不代表 raycast profile 已验证 |

该表是源码检查分组，不代表家族内行为完全相同；有新分支时要拆 profile。Fabric Yarn 的 1.21.2、1.21.4、1.21.6 API 都列出 crosshair selector `findCrosshairTarget(camera, blockInteractionRange, entityInteractionRange, tickDelta/tickProgress)` 和 `ensureTargetInRange`。这确认这些版本的 selector 接收分开的 block/entity range 与渲染 tick 参数；API 文档没有方法体，不能据此断言方块/实体优先顺序、该参数如何插值、动作是否复用缓存 target，或其它版本行为。

不能据当前 repo 或单个版本的 API signature 推断所有客户端版本在 pick、attack、use-item 的调用先后或 tie-break 完全相同。每个 profile 在启用 `DEFINITE_MISS` 或返回确定跨类型 target 前需有：

- 该版本动作消费的 eye/look/tick 来源；
- render tick interpolation、camera pose 和动作复用 cached hit result 还是现场重算；
- range 与 block/entity 选择顺序；
- 起点在方块内部、流体和超 owner shape 的规则；
- DDA 轴 tie、形状面 tie、端点 epsilon；
- 用对应版本客户端的可复现行为或可信版本源码建立 oracle；不能以当前实现自己的算法产生预期值。

缺少已验证的 profile 时，公共 picker 返回 `AmbiguousTarget`，Rotation 检查只返回 `UNKNOWN` 或 `POSSIBLE_HIT`。`WorldRayTrace` 兼容路径为放置预测保留旧结果；Rotation 检查不回退到旧整方块处罚逻辑。服务器版本的包转换（例如 Via 系列）需单独验证；无法识别转换后的语义时同样放行。

## 后续施工顺序

1. **核对形状边界**：按下方矩阵审计 selection、movement 和动态工厂，记录未覆盖分支。对超出暂定外延的形状调整枚举范围，验证前保留 `UNKNOWN_SHAPE_BOUNDS`。
2. **还原动作候选**：按动作关联接收和后续 flying 的世界状态、位置和朝向；覆盖 0.03、跳 tick、快速转向、传送和 duplicate packet。缺少历史时保留 `UNKNOWN`，不能直接移除 `replay()` 的未知合并。
3. **客户端对照**：按 client/server/translation/action 组合验证选择形状、流体、面、距离和方块/实体优先级。用独立客户端轨迹验证确定结果，覆盖每个版本边界。
4. **验证其他消费者**：对比 Interact 的取消率、Reach 结论、Aim 样本准入、放置和桶预测的 `HitData`、ack、重同步及后续状态。先实现预测未知状态的传播，再切换预测路径。
5. **测量和启用**：在同一批真实回放上比较耗时、分配、未知率、旧新判定和 buffer 分布。只对候选完整且通过对照的组合启用确定拾取或 Rotation 处罚。

## 验收矩阵

新增实现后应由独立测试覆盖，不能只用与实现相同的算法构造期望值。

### 几何边界

- 六个面、十二条棱、八个角；正反方向；轴向和近轴向；起点在盒内；起终点刚好在面/角；零长度 segment。
- 平行面、近似平行、小于/等于/大于既有 epsilon 的交点。
- 多个复合 box 同时命中、box 面重叠，face tie-break 稳定。
- DDA 精确跨面、跨棱、跨角；两轴/三轴完全相等；负坐标、整数边界、端点恰在边界。
- shape 超出 owner cell，并被旁边 ray cell 穿过；动态连接形状在邻居 state 变化后更新。

### 语义和调用顺序

- block selection、item use、fluid bucket、powder snow、lily pad、place、break、attack、visibility 分开验证 range 和遮挡规则。
- legacy/unified 可见性，眼睛 cell、目标内部、邻居搜索边缘及 30 步截断。
- queued place/break 与 position-only、rotation-only、combined flying 包的排列；小于/大于 15 ms；多个队列动作；packet cancellation/resync。
- 在动作接收后 world state 变化时，确认查询使用正确 selection snapshot。
- 对每类 consumer 注入 `POSSIBLE_HIT/UNKNOWN`，验证不取消、不增减违规 buffer、不写确定预测块、不制造 reach/hitbox/miss 样本，并确认依赖未知预测的 checks 会 fail open。
- ray corridor 穿过 unloaded chunk、pending column、world replacement 或缺 section 时，验证 `getBlock()` 的 air fallback 不会被视为确定无遮挡/`NoTarget`。

### 不确定性

- `didLastMovementIncludePosition` 两种值、`canSkipTicks` 两种值、0.03 client cohorts、0.0002 cohort、vehicle、teleport、duplicate packet。
- 每种条件下完整候选集的并集；候选缺失、entity `appendMovementBoxes()==false`、未知 shape extent、未知 version profile。
- 性质要求：若任一合法候选命中，最终结果不得为 `DEFINITE_MISS`；任何关键数据不完整不得为 `DEFINITE_MISS`。

### Shape extent

- 穷举每个 `HitboxData` enum/factory、`CollisionData` fallback 和所有 `CollisionFactory` / `HitBoxFactory` 动态类。
- 对每个状态枚举、client/server version 组合、neighbor connection pattern、held-item / target flag 和 offset seed，断言输出所有 AABB 都落在声明的 owner-relative bounds 内。
- 至少覆盖 `FROGSPAWN`、`LECTERN`、`PITCHER_CROP`、offset blocks、short/extended piston、旧/新 fence gate、fence/wall、ViaVersion 替换状态。
- 动态枚举无法穷举时，以公式上下界证明，再用边界输入测试；不能用随机采样单独证明界限。

### 性能

以同一组真实回放测量每动作耗时、分配数、每射线访问 cell 数、每 cell shape box 数和缓存命中率。只在结果语义对齐后比较性能。短射线很可能受对象分配支配，因此先复用数组/局部 scratch，不先引入复杂全局缓存。

## 结论

现有架构能够支撑共享 raycast 几何核心，但不能在不改变业务语义的情况下把所有 raycast 变成一个“统一最近命中”。安全可施工的目标是共享几何运算、上下文快照与完整性结果，同时保留按 client version 和动作类型划分的策略层。

在 Grim 的模型完整时，可以把完整候选集合上的 definite miss 作为 `BlockRayCast` 方块朝向判定的唯一违规依据。对于 0.03、队列时序、超 owner shape、实体插值或版本语义尚未完整表示的情况，系统必须返回 possible/unknown 并放行。因此可以把误报风险限制在模型边界内；无法仅凭现有数据承诺对全部 Minecraft 版本、所有输入状态“绝无误判”。
