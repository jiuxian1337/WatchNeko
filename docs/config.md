# `config.yml` 详解

这是 WatchNeko 的**主配置文件**，控制所有检测的开关、灵敏度、性能表现和数据库。

位置：`plugins/WatchNeko/config.yml`

改完之后输入 `/watchneko reload` 生效（**数据库设置除外**，那个必须重启服务器）。

> ⚠️ **升级插件后，新增的配置项会自动补进你已有的 `config.yml`。** 插件启动时和运行 `/watchneko reload` 时，会连同注释补齐缺失项，并保留已有配置值。
>
> - 补之前会先备份成 `config.yml.bak`（`messages.yml` / `discord.yml` 同理）。
> - 只补缺失的键，不会覆盖你改过的值，也不会删任何东西。
> - 控制台会打印补了哪些键。
> - `punishments.yml` **不在**补齐范围内，那是你自己的数据。
> - 如果你的文件格式被手工改坏到无法识别，插件会原样保留、不做修改。

文件末尾的 `config-version` 是**插件自己写的标记**，表示「这个文件最后一次被哪个版本处理过」。它不参与判断要不要补键；**每次启动都会检查全部键，缺什么补什么**，然后把这一行改写成当前版本号。不要手动改这一行。

---

## 目录

- [alerts — 提醒](#alerts--提醒)
- [verbose — 详细模式](#verbose--详细模式)
- [check-for-updates — 启动时打印版本](#check-for-updates--启动时打印版本)
- [client-brand — 客户端品牌](#client-brand--客户端品牌)
- [spectators — 旁观者隐藏](#spectators--旁观者隐藏)
- [max-transaction-time — 超时踢出](#max-transaction-time--超时踢出)
- [数据包相关](#数据包相关)
- [Simulation — 移动模拟](#simulation--移动模拟)
- [其余检测的单独设置](#其余检测的单独设置)
- [exploit — 漏洞缓解](#exploit--漏洞缓解)
- [AnalysisA — 云端旋转检测](#analysisa--云端旋转检测)
- [实验性检查](#实验性检查)
- [移动预测开关](#移动预测开关)
- [物品使用重置](#物品使用重置)
- [数据包限制](#数据包限制)
- [飞行与鞘翅的延迟限制](#飞行与鞘翅的延迟限制)
- [history — 违规历史子系统](#history--违规历史子系统)

---

## `alerts` — 提醒

```yaml
alerts:
    print-to-console: true
    proxy:
        send: false
        receive: false
    hover:
        enabled: true
    click:
        enabled: true
        command: "/watchneko spectate %player%"
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `print-to-console` | `true` | 除了发给有权限的玩家，是否**同时在控制台打印**作弊信息 |
| `proxy.send` | `false` | 是否把本服的作弊信息**发给同一代理下的其他子服** |
| `proxy.receive` | `false` | 是否**接收**其他子服发来的作弊信息 |
| `hover.enabled` | `true` | 鼠标悬停在提醒上时，是否显示详细信息（检查名称、延迟、版本、客户端、灵敏度等） |
| `click.enabled` | `true` | 提醒是否**可点击** |
| `click.command` | `/watchneko spectate %player%` | 点击后执行什么命令。`%player%` 会被替换成作弊玩家名字 |

### 跨服提醒

如果你用 BungeeCord 或 Velocity 开了多个子服，想让 A 服的管理员也能看到 B 服的作弊提醒：

**每个子服**都这样设置：

```yaml
alerts:
    proxy:
        send: true      # 把本服的作弊信息发出去
        receive: true   # 接收别的服发来的
```

> **Velocity 用户注意**：必须在 Velocity 的配置里启用 `bungee-plugin-message-channel`，否则跨服消息传不过去。

### 提醒的显示效果

`hover` 打开后，把鼠标停在提醒上会看到：

```text
检查解释: 玩家攻击距离过远
详细信息:
距离 3.14 方块
延迟: 46
版本: 1.8.9
客户端型号: lunarclient
水平灵敏度: 100%
垂直灵敏度: 100%
FastMath: false
```

这些文字在 [`messages.yml`](messages.md) 的 `alerts-hover-format` 里改。

---

## `verbose` — 详细模式

```yaml
verbose:
    print-to-console: false
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `print-to-console` | `false` | 玩家开启 verbose 后，是否**同时打到控制台** |

平时检测攒够一定次数才提醒一次（防止刷屏），开启 verbose 后**每一次拉回都显示**，不做缓冲。

设置成 `true` 会让控制台很吵，建议排查问题时临时打开，查完就关。

---

## `check-for-updates` — 启动时打印版本

```yaml
check-for-updates: true
```

| 值 | 效果 |
|---|---|
| `true`（默认） | 服务器启动时，在**控制台打印一次当前版本号** |
| `false` | 不打印 |

> ⚠️ **这个选项不会检查有没有新版本**，它只在启动时打印一次当前版本号。想知道有没有新版，请自己看 [Releases 页面](https://github.com/jiuxian1337/WatchNeko/releases)。

---

## `client-brand` — 客户端品牌

```yaml
client-brand:
    ignored-clients:
        - "^vanilla$"
        - "^fabric$"
        - "^lunarclient:v\\d+\\.\\d+\\.\\d+-\\d{4}$"
        - "^Feather Fabric$"
        - "^labymod$"
    disconnect-blacklisted-forge-versions: true
```

玩家进服时会显示「某某用某客户端加入了游戏」。这个设置决定**哪些客户端不提示**。

| 设置 | 默认 | 说明 |
|---|---|---|
| `ignored-clients` | 见上 | 匹配这些**正则表达式**的客户端不提示 |
| `disconnect-blacklisted-forge-versions` | `true` | 禁止特定 Forge 版本进入 |

### `ignored-clients`

这里填的是**正则表达式**。默认忽略了原版、Fabric、Lunar、Feather、LabyMod，用这些的人多，全提示会刷屏。

**想让所有人都不提示**（等于关掉这个功能）：

```yaml
    ignored-clients:
        - ".*"
```

`.*` 匹配任何内容。

**想只提示 Lunar 客户端**（反过来做，其他都不提示）：

```yaml
    ignored-clients:
        - "^(?!lunarclient).*$"
```

**常见客户端的匹配写法**：

默认文件里已经写好的这 5 条：

| 客户端 | 正则 |
|---|---|
| 原版 | `^vanilla$` |
| Fabric | `^fabric$` |
| Lunar Client | `^lunarclient:v\\d+\\.\\d+\\.\\d+-\\d{4}$` |
| LabyMod | `^labymod$` |
| Feather | `^Feather Fabric$` |

> ⚠️ **其他客户端（Badlion、Forge 等）的品牌字符串没有可靠来源**，别照抄网上的值。
>
> 想确认某个客户端的准确名字，**让它进服，看聊天栏显示的 `%brand%`**（需要先清空 `ignored-clients`），把那串字原样填进来。

> 写成 `^名字$` 表示「完全等于这个名字」。注意 YAML 里反斜杠要写两个（`\\d` 而不是 `\d`）。

### `disconnect-blacklisted-forge-versions`

黑名单：**Forge 1.18.2 – 1.19.3**。这些版本的 Forge 内置了**攻击距离修改**功能。

| 值 | 效果 |
|---|---|
| `true`（默认，**推荐**） | 这些 Forge 版本的玩家**进不来服务器** |
| `false` | 允许他们进来。**自行承担风险**，他们天然有比正常玩家更远的攻击距离 |

报错信息会告诉玩家为什么进不来，可以在 `messages.yml` 的 `disconnect.blacklisted-forge` 里改。

---

## `spectators` — 旁观者隐藏

```yaml
spectators:
    hide-regardless: false
    allowed-worlds:
        - ""
```

用 `/watchneko spectate` 旁观玩家时，你在他的玩家列表里是**隐藏的**。这两个设置控制隐藏规则。

| 设置 | 默认 | 说明 |
|---|---|---|
| `hide-regardless` | `false` | `true` = 有 **`watchneko.spectate`** 权限的人**只要在线就隐藏**，不管他在不在旁观 |
| `allowed-worlds` | `- ""` | 见下方说明 |

**`allowed-worlds` 的效果**：

| 列表内容 | 实际效果 |
|---|---|
| `- ""`（默认） | 列表视为空 → **所有世界都隐藏** |
| `- "arena"` | **只在 arena 隐藏**，其他世界谁都能看见你 |

例如只在两个世界隐藏：

```yaml
    allowed-worlds:
        - "arena"
        - "pvp_world"
```

> 旁观者之间**互相可见**（两个管理员同时旁观时能看到对方）。

---

## `max-transaction-time` — 超时踢出

```yaml
max-transaction-time: 60
```

**玩家多久没回应反作弊的确认数据包，就把他踢出。** 单位：秒。

踢出原因是 `disconnect.timeout`（可以在 `messages.yml` 里改）

| 值 | 说明 |
|---|---|
| `60`（默认） | 一分钟 |
| 调**大** | 网络差的玩家不容易被误踢，但网络卡顿的外挂能活更久 |
| 调**小** | 外挂更容易断线，但可能误踢高延迟玩家 |

> **正常不用改。** 除非你的服务器玩家普遍延迟极高（比如跨国），可以调到 120。

> ⚠️ **有效范围是 1–180**。填超出这个范围的数字，插件会把它夹回范围内，并在控制台警告：
>
> ```text
> Detected invalid max-transaction-time! This setting is clamped between 1 and 180 to prevent issues.
> ```
>
> 设太高会导致内存占用问题。

---

## 数据包相关

```yaml
disable-pong-cancelling: false
cancel-duplicate-packet: true
ignore-duplicate-packet-rotation: false
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `disable-pong-cancelling` | `false` | 阻止插件取消玩家发来的 pong 响应。**除非你明确知道自己在干什么，否则别动** |
| `cancel-duplicate-packet` | `true` | 撤销重复的移动数据包。修复 1.8 服务器上 1.17–1.20.5 玩家的「桶不同步」问题（[MC-12363](https://bugs.mojang.com/browse/MC-12363)）。Mojang 已在 1.21 修复，所以这项只对旧版本生效 |
| `ignore-duplicate-packet-rotation` | `false` | 处理重复数据包时，是否**忽略里面的转头数据** |

开启它可以改善和其他反作弊的兼容性，但可能导致数据包限制器出问题。

---

## `mitigate-damage` — 检测命中后压低伤害

```yaml
mitigate-damage:
    enabled: true
```

`enabled: false` 时所有检测的减伤都不生效，玩家不受影响。

开启时，命中某些启发式瞄准检测的玩家会在一段时间内**打不出伤害**：攻击照常发出、动画照常播放，但伤害值乘以 0.05。时长由各检测自己决定（见 `AnalysisC` / `AnalysisD` / `AnalysisE` / `AnalysisF` / `AnalysisG` 的 `mitigate-damage-ms`），其余检测统一 2000 毫秒。

> 攻击包不会被取消：玩家仍然能挥剑、能打出击退，只是这一次和接下来几秒内的伤害被压到 5%。

---

## `Simulation` — 移动模拟

检测玩家移动是否违反游戏物理，抓 Fly、Speed、Step 等。

```yaml
movement:
    engine: unified
```

`movement.engine` 默认使用 `unified`。统一引擎按客户端确认推进虚拟世界，并使用版本化方块碰撞盒和实体位置候选。设为 `legacy` 可切回旧引擎。运行 `/watchneko reload` 后，新连接采用新设置。已连接的玩家重新加入后切换引擎。可以用 `/watchneko perf` 查看每个引擎的连接数。

```yaml
Simulation:
    setback-decay-multiplier: 0.999
    threshold: 0.03
    immediate-setback-threshold: -1
    max-advantage: 3
    max-ceiling: 4
    setback-violation-threshold: 1
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `threshold` | `0.03` | **判定阈值**，单位是方块。玩家偏移超过这个值就记录 |
| `setback-decay-multiplier` | `0.999` | 玩家**表现正常时**，累计违规乘以多少 |
| `immediate-setback-threshold` | `-1`（关闭） | 单次偏移超过多少就**立刻拉回**。`-1` = 关闭 |
| `max-advantage` | `3` | 累计偏移达到多少就拉回 |
| `max-ceiling` | `4` | 累计违规的**上限** |
| `setback-violation-threshold` | `1` | 达到多少违规等级才拉回。`1` 是旧行为 |

### 优势（advantage）

玩家实际位置比模拟位置多走的距离，单位是方块。

- 每次玩家移动，插件算出「按照游戏物理他最多能走到哪」，然后和他实际位置比
- 差得越多，优势越大
- 优势累计到 `max-advantage` 就拉回
- 玩家合法移动时，优势按 `setback-decay-multiplier` 慢慢衰减

**默认配置下的衰减曲线**：50 秒后，玩家的容忍度从 4 格降到 1 格。可视化曲线：
- [衰减曲线](https://www.desmos.com/calculator/4lovswdarj)
- [违规累积曲线](https://www.desmos.com/calculator/d4ufgxrxer)

### 常见调整

| 症状 | 怎么调 |
|---|---|
| 玩家被误拉回（尤其用 OptiFine 的） | 把 `threshold` 调大，比如 `0.05` |
| OptiFine 的 FastMath 误报 | `threshold` 设到 `0.001` 可以减少误报 |
| 漏掉外挂 | 把 `threshold` 调小，但误报会变多 |
| 玩家被拉回得太晚 | 设置 `immediate-setback-threshold`，比如 `0.07` |

**没有明确问题不要改默认值。**

---

## 其余检测的单独设置

### `Phase` — 穿墙

```yaml
Phase:
    setbackvl: 1
    decay: 0.005
```

`Phase` 默认启用，累计违规等级超过 `setbackvl` 时拉回。随包的 `punishments.yml` 用独立的 `Phase` 组记录和提醒。已有服可把随包的 `Phase` 组加入现有处罚配置，再运行 `/watchneko reload` 启用。

### `NoFallB` — 摔落伤害伪造

```yaml
NoFallB:
    ignore-teleport: false
```

| 值 | 说明 |
|---|---|
| `false`（默认） | 正常检测 |
| `true` | 忽略传送导致的摔落距离重置。**如果玩家莫名其妙摔伤，改成 `true` 并去 GitHub 提 issue** |

### 方块放置与挖掘

```yaml
AirLiquidPlace:
    cancelvl: 0
FabricatedPlace:
    cancelvl: 5
BlockRayCast:
    cancelvl: 0
```

`BlockRayCast` 对放置、点击方块和挖掘共用一个违规值（VL），使用统一射线检查目标、点击面、距离和遮挡。射线按客户端版本选择方块选择规则；跨版本方块状态通过 ViaVersion 映射。射线方向只取 C03 移动包报告的朝向；动作包携带的朝向不参与判定。动作紧邻转向时，会将符合时序条件的相邻 C03 朝向分别作为候选比对。世界快照或目标形状无法确认时会 fail open；客户端未上报位置时，会在位置容差内判定，只有结果取决于未上报的位置时才 fail open。`cancelvl` 按该检测自身的 VL 判断。接收时确认的违规取消当前动作；回放确认的违规无法撤销已处理的包，会拉回位置并取消后续的挖掘确认或下一次放置。

> 🚨 **关闭要填 `-1`，`0` 是最激进的值。**
>
> | 值 | 实际效果 |
> |---|---|
> | `-1` | **永不取消**（唯一能关闭的值） |
> | `0` | **从第 1 次违规就取消**（最激进） |
> | `5` | 违规满 5 次后取消 |
>
> 默认配置里 `AirLiquidPlace: cancelvl: 0` 就是**它一抓到就取消放方块**。

### `ScaffoldA` – `ScaffoldD`、`ScaffoldG` — 自动搭桥

```yaml
ScaffoldA:
    cancelvl: 5
    cancel-for-ms: 500
```

| 设置 | 说明 |
|---|---|
| `cancelvl` | 违规多少次后触发取消（`-1` 关闭，`0` = 第一次就触发） |
| `cancel-for-ms` | 触发后，**持续取消放置多少毫秒**。**填 `0` 或负数等于关闭这项功能** |

取消只作用于触发检测的玩家，限制其点击脚下方块进行放置。传送后限制解除。

`ScaffoldG` 在服务端确认同层搭桥放块后检查视角抖动。默认达到 5 VL 时触发伤害缓解，并在接下来的 500 毫秒内取消后续放置。已确认的方块保留。将 `ScaffoldG.cancelvl` 设为 `-1` 可关闭这两项干预。

`ScaffoldB` 还有更细的开关：

```yaml
ScaffoldB:
    angle: true            # 检查放置时是否没朝向支撑方块面
    time:
        active: true       # 检查低头连续搭路的放块间隔
        average: 2         # 平均间隔低于多少 tick 判定
    sprint: true           # 检查冲刺后短时间向下放块
    rotate:
        active: true       # 检查放置后下一 tick 的水平转向变化
        difference: 90     # 触发判定的最小偏航差值
    tool-switch: true      # 检查放置后是否切换了快捷栏
    cancelvl: 10
    cancel-for-ms: 500
```

想临时关掉某一项，把它设成 `false`。

`ScaffoldE` 只统计可关联到服务端确认的连续搭桥放置的短潜行。违规处理由 `punishments.yml` 设置，原先的 `ScaffoldE.cancelvl` 已移除。

### `NoSlowA` — 用物品不减速

```yaml
NoSlowA:
    threshold: 0.01
    buffer-threshold: 2
    buffer-decay: 0.2
    setbackvl: 0
    decay: 0.25
```

吃东西、拉弓、喝药时应该减速，外挂会取消这个减速。

| 设置 | 说明 |
|---|---|
| `threshold` | 多少偏移算作弊。**0.03–0.2 之间的值和原版 NoSlow 一致** |
| `buffer-threshold` | 缓冲值达到多少才判定。越小越敏感 |
| `buffer-decay` | 玩家正常使用物品并被减速时，每 tick 减少多少缓冲值 |
| `setbackvl` | 违规多少次拉回。`0` = 不拉回 |
| `decay` | 玩家正常使用物品并被减速时，违规值衰减多少 |

### `NoSlowC` — 物品减速双候选

`NoSlowC.enabled` 默认为 `true`。它用同一帧的移动预测分别验证减速和未减速两组候选。两组证据都须在同一段物品使用期间出现。达到补算上限的未决帧不计证据。

默认处罚配置通过 `NoSlow` 组匹配此检查。自定义组仅列出特定检查名时，可把 `NoSlowC` 加入对应组。

| 设置 | 默认值 | 说明 |
|---|---:|---|
| `fit-distance` | 0.003 | 候选可拟合位移的最大残差，单位为方块。 |
| `reject-distance` | 0.012 | 排除整组候选的残差下限，须大于 `fit-distance`。 |
| `required-unslowed-ticks` | 4 | 同一物品使用段内需要的纯未减速证据帧数。 |
| `max-additional-candidates` | 64 | 每个移动帧在主预测之外最多计算的碰撞候选数。 |

### `VelocityA` / `VelocityB` — 击退

检测「被打不后退」外挂（AntiKnockback）。

```yaml
VelocityA:
    setback-decay-multiplier: 0.999
    threshold: 0.03
    immediate-setback-threshold: 0.1
    max-advantage: 1
    max-ceiling: 4
VelocityB:
    threshold: 0.0003
    setbackvl: 10
```

| 设置 | 说明 |
|---|---|
| `threshold` | 判定阈值，单位方块。偏移超过它就记录 |
| `max-advantage` | 累计偏移达到多少就拉回 |
| `immediate-setback-threshold` | 单次偏移超过多少立刻拉回 |
| `setback-decay-multiplier` | 表现正常时累计值衰减的倍率 |
| `max-ceiling` | 累计值的上限 |
| `setbackvl`（仅 VelocityB） | 违规多少次后拉回 |

> ⚠️ **`threshold` 的量级很小。**
>
> - `VelocityA` 默认 `0.03`
> - `VelocityB` 默认 `0.0003`（小数点后多两个零）
>
> 这两个值写错一个数量级，检测会失效或大量误报。改之前先记下原值。
>
> `max-advantage` / `immediate-setback-threshold` 填负数会被当成 `Double.MAX_VALUE`（等于关闭）。

### `TimerA` / `TimerLimit` / `VehicleTimer` — 时间加速

```yaml
TimerA:
    setbackvl: 10
    drift: 120
TimerLimit:
    ping-abuse-limit-threshold: 1000
VehicleTimer:
    setbackvl: 10
```

| 设置 | 说明 |
|---|---|
| `TimerA.drift` | 玩家卡顿时**可以攒下来的毫秒数**，供之后补偿 |
| `TimerLimit.ping-abuse-limit-threshold` | 检查延迟时对 timer 余额的限制。**合法玩家延迟超过这个值可能被误拉回**，填 `-1` 关闭 |

> ⚠️ **`drift` 不能设太高**。设太高可能让 1.8 服务器的「快速使用 / 快速治疗 / 快速弓箭」绕过检测。**120 毫秒是比较好的平衡点。**

### `Reach` — 攻击距离

```yaml
Reach:
    threshold: 0.03
    block-impossible-hits: true
    enable-post-packet: false
```

| 设置 | 说明 |
|---|---|
| `threshold` | 碰撞箱扩大多少。`0.0005` 能检测到 3.0005 以上的攻击距离 |
| `block-impossible-hits` | 是否**取消**那些明确不可能的攻击 |
| `enable-post-packet` | 每个 tick 末多发一个数据包来检查。**会增加所有玩家的带宽占用** |

只建议专注 1.8 PvP 的服务器开启；关闭也能抓到外挂，只是少一点。

> `threshold: 0.03`：1.9–1.18.1（不含 1.18.2）或某些客户端/服务器组合存在 **0.03 的距离增加**，这是协议变更导致的。这个检查在 **1.8 服务器上的 1.7/1.8 客户端**效果最好。

### `Hitboxes` — 攻击命中盒

```yaml
Hitboxes:
    threshold: 0.03
```

`threshold` 只控制 `Hitboxes` 自己的目标盒扩大值。旧配置缺少该项时沿用 `Reach.threshold`。显式配置后，两项阈值独立生效，均不影响 `EntityRayCast`。

### `Baritone` — 挖掘与放置瞄准

`Baritone.enabled` 默认为 `true`。检测观察挖掘前的精确转向和持续瞄准、已确认放置前的转向，以及挖掘时俯仰固定且水平往复转动的行为。固定俯仰判定需要近期挖掘瞄准证据或第二批独立方块上的复现。四种行为共用 `Baritone` 的违规计数，详细告警包含触发的模式。

随包的 `Baritone` 组只记录和告警。已有服务器使用当前 `punishments.yml` 中匹配 `Baritone` 的规则。

### `XRayA`、`XRayB`、`XRayC` — 矿脉发现行为

三项默认开启。将对应检查的 `.enabled` 设为 `false` 可关闭。每项的 `blocks` 留空时继承 `XRay.blocks`，默认观测钻石矿、深层钻石矿和远古残骸。

| 检测 | 判定 |
|---|---|
| `XRayA` | 统计在爆炸露矿之前已经对封闭矿石开始挖掘的发现。能识别引爆者时，只统计其他来源的爆炸。同一爆炸在一个窗口只贡献一次命中，默认每 8 个有效发现评估一次。 |
| `XRayB` | 在两次独立矿脉发现之间，从挖出的相邻方块计算连通路线和高度变化。当前矿点须由这一段挖掘揭开。露出前已经开始挖掘的矿点加权，经过自然开口的矿道降低权重。`fake-cave-detection` 为告警提供人工矿道上下文。 |
| `XRayC` | 在破坏首块之前用 26 邻接搜索矿脉。每个计分样本都要求挖掘开始时矿石仍封闭，且服务端之后确认该矿石露出。默认连续 3 个符合条件且少于 4 块的完整矿脉会触发告警。 |

已加载且属于当前区域的方块才参与扫描。A、B 使用半径 5 格、最多读取 96 个方块的矿脉扫描，C 使用自己的 `distance` 和 `max-scan-blocks`。有自然开口与矿石直接相邻时，环境判为开放。矿石的放置、搬运和已发现记录在本次插件运行期间跨区块卸载和配置重载保留。随包规则只记录和提醒。

升级时，原 `XRayD/E/F` 的配置分别迁移到 `XRayA/B/C`，旧版共用列表迁移到 `XRay.blocks`。迁移保留已有的 `enabled: false`。旧处罚规则中的检查名和权限仍可匹配。已有服务器若缺少对应的处罚组，可将下例加到 `Punishments` 下。

```yaml
    XRayA:
        remove-violations-after: 300
        checks:
            - "XRayA"
        commands:
            - "1:1 [log]"
            - "1:1 [alert]"
```

### `FairReach` — PvP 延迟补偿上限

```yaml
FairReach:
    enabled: true
    block-impossible-hits: false
    max-ping-compensation-ms: 300
    reach-leniency: 0.1
```

FairReach 比较常规补偿和设有延迟上限时的攻击距离，只评估玩家之间的攻击。默认开启，通过服务端日志中的 `[FairReach]` 和 `would block` 记录观察结果。将 `block-impossible-hits` 设为 `true` 可拦截这些命中。

`max-ping-compensation-ms` 设置目标位置等待回执的补偿上限。检测额外给目标位置插值留出时间。`reach-leniency` 是额外的距离容差，单位为方块。结果单独记录，与作弊违规和自动处罚分开。

### `CrashJ` 至 `CrashS` — 实验性收包防护

这十项检查由 `experimental-checks` 启用，并由 `Crash` 组匹配。协议格式错误仍按该组的规则记录违规，随包规则会在首次违规时踢出玩家。达到服务端配置的内容、流量或频道限制时，检查会丢弃对应包并限频记录到控制台。这类丢包独立于处罚组和 `packet-spam-threshold` 的违规计数。Tab 补全与插件频道的自定义限制列表默认留空。

检查覆盖书本编辑、创造模式物品、收包频率、插件频道、告示牌、配方、命令补全和背包数据。

- `CrashJ` 和 `CrashL` 的速率按配置持续补充预算，默认可吸收约两秒额度的短时突发。`CrashJ.min-edit-interval-ms` 限制平均编辑速率。`CrashL` 会排除 WatchNeko 已匹配的事务回包。
- `CrashN.max-packet-bytes` 按包 ID 之后的载荷长度计数。`CrashO.max-payload-bytes` 最高为 PacketEvents 支持的 32,767 字节，`BungeeCord` 与 `bungeecord:main` 视为同一频道。
- `CrashP.max-sign-line-bytes` 默认是 1,152 字节，可容纳协议允许的 384 个 UTF-16 单元。已有配置中的旧默认值 384 按新默认上限处理。
- `CrashQ` 支持 1.21.2 及以上版本的配方公告，收到同协议的完整配方书后才校验公告 ID。`CrashS` 在原生协议下用已确认的窗口布局检查槽位范围。

### `PingSpoofB` / `C` / `D` — 延迟伪造

```yaml
PingSpoofB:
    cancelVL: 0
PingSpoofC:
    cancelVL: 0
PingSpoofD:
    cancelVL: 0
    base-pending-allowance: 8
    max-ping-ticks: 20
```

`PingSpoofD` 的两个参数：

- `base-pending-allowance`：叠加 ping 容错之前，基础允许的待确认事务数
- `max-ping-ticks`：根据 ping 推导的额外容错**最多**这么多个 50ms tick

> 📌 这三个的 `cancelVL: 0` 同样是**「第一次违规就取消」**的意思（和上面 `cancelvl` 规则一致，只是大小写不同）。想关掉就填 `-1`。

### `EntityRayCast` — 攻击与右键实体

```yaml
EntityRayCast:
    cancelvl: 0
```

`cancelvl` 设为 `0` 时，接收阶段确认的第一次违规会取消操作；设为 `-1` 时只记录违规。动作紧邻转向时，回放确认违规后无法撤销原攻击，会持续取消后续攻击，直到一次攻击被明确判定为合法；回放确认攻击违规时还会在 250 毫秒内将造成伤害降至 5%。

`EntityRayCast` 使用统一射线逐包检查目标实体、范围和方块遮挡，覆盖攻击、普通右键和带点击位置的右键。实体与遮挡方块状态来自补偿快照；无法确认目标形状、插值、世界状态或动作位置时会 fail open。射线方向只取 C03 移动包报告的朝向，实体动作包携带的朝向不参与判定；动作紧邻转向时，会将符合时序条件的相邻 C03 朝向分别作为候选比对。`Reach` 和 `Hitboxes` 分别保存攻击快照，在下一次有效移动或客户端刻结束时独立判定。三项检测分别控制启用、豁免和 VL。关闭 `Reach.block-impossible-hits` 仍允许 `EntityRayCast` 取消违规包。

**旧服升级**：`punishments.yml` 不会自动补齐。将新版默认文件中的 `BlockRayCast` 和 `EntityRayCast` 两组复制到 `Punishments` 下，或在自定义组的 `checks` 中添加对应名称。仅有 `Place`、`Break`、`Interact` 时，新检测不会启用。旧配置键和权限不会自动映射。

| 旧检测 | 新检测 | 默认 `cancelvl` |
|---|---|---|
| FarPlace、PositionPlace、RotationPlace、FarBreak、PositionBreakA、RotationBreak、InteractA | BlockRayCast | 0 |
| InteractB、InteractC | EntityRayCast | 0 |

按新名称重新设置 `watchneko.exempt.<检测名小写>` 和 `watchneko.nomodifypacket.<检测名小写>`。例如 `watchneko.nomodifypacket.entityraycast` 只禁止 `EntityRayCast` 改包。

### `AutoclickerA` — 连点器

```yaml
AutoclickerA:
    max-delay-ticks: 25
    stack-size: 100
    window-size: 20
    require-move-within-ms: 500
    require-attack-within-ms: 7000
    entropy-jiff-min: 0.04
    entropy-jiff-max: 0.06
```

| 设置 | 说明 |
|---|---|
| `max-delay-ticks` | 收集挥手延迟，`ticks = 毫秒 / 50`，大于等于这个值的不计入 |
| `stack-size` | 收集多少个样本后开始分析 |
| `window-size` | 每个窗口的样本数（用于峰度/熵分析） |
| `require-move-within-ms` | 需要最近这么多毫秒内有移动包 |
| `require-attack-within-ms` | 需要最近这么多毫秒内有攻击包 |
| `entropy-jiff-min` / `max` | 熵的判定区间 |

这些参数通过统计学方法分析点击规律。改动前建议先用 `/watchneko verbose` 观察一段时间，确认默认值在你服务器上是否误报。

### `AutoclickerB` — 有序点击窗口

`AutoclickerB.enabled` 默认为 `true`。它采集对有效目标的攻击包到达间隔，比较两段连续、互不重叠的窗口。检查会跳过近常量窗口和具有显著短周期节拍的窗口，过短或过长的间隔会中断采样。

随包配置通过 `InputTiming` 组记录和告警。保留自定义处罚文件的服务器可将 `AutoclickerB` 加入观察组。

配置只有旧的 `AutoclickerF` 区段时，插件会将它迁移至 `AutoclickerB` 并保留设置。两个区段同时存在时使用 `AutoclickerB`。旧名仍可用于自定义处罚和权限。

| 设置 | 默认值 | 说明 |
|---|---:|---|
| `window-size` | 24 | 每段窗口的间隔数。 |
| `required-matches` | 2 | 连续匹配的独立窗口对数。 |
| `max-gap-ms` | 350 | 可计入窗口的最大间隔。 |
| `combat-window-ms` | 3000 | 战斗采样在上次攻击之后保留的最长时间。 |
| `min-correlation` | 0.95 | 两段序列的最低 Pearson 相关系数。 |
| `max-relative-error` | 0.10 | 两段间隔的最大相对平均绝对差。 |
| `min-deviation-ms` | 4.0 | 两段窗口各自所需的最低标准差。 |

### `CPSLimit` 可选近战规则

```yaml
CPSLimit:
    enabled: true
    max-cps: 20
    damage-multiplier: 0.25
    duration-ms: 250
```

插件默认在玩家交战期间统计主手挥手。最近一秒的点击数持续超过 `max-cps` 时，近战 PvP 命中在 `duration-ms` 内按 `damage-multiplier` 结算。若已有更低的伤害倍率，取较低值。可将 `CPSLimit.enabled` 设为 `false`，也可通过 `watchneko.exempt.cpslimit` 豁免指定玩家。

### `AutoTotem` — 图腾补充时序

开启 `experimental-checks` 后生效，`AutoTotem.enabled` 可单独关闭。检查关联副手图腾触发事件和发给玩家的状态包，将点击包与背包事件配对，并在下一刻核对副手。检测依据是鼠标拾取后放入副手的快速点击配对，每次触发最多贡献一个样本。

| 设置 | 默认值 | 说明 |
|---|---:|---|
| `sample-size` | 8 | 鼠标补充方式的采样窗口大小。 |
| `rapid-pairs` | 4 | 鼠标拾取后快速放入副手的最少次数。 |
| `rapid-gap-ms` | 5 | 两次点击的接收间隔上限。 |
| `max-replenish-ms` | 1500 | 发送图腾状态包至收到补充操作的最长时间。 |
| `max-deviation-ms` | 15 | 为已满足快速点击条件的窗口标注节奏一致性的标准差上限。 |

时间使用状态包发送和补充包接收时刻。网络合包可能压缩点击间隔，相近时间收到其他包的样本会跳过。默认 `AutoTotem` 惩罚组记录并提醒，已有服务器需在自己的 `punishments.yml` 中增加匹配 `AutoTotem` 的规则。

### 瞄准检测

```yaml
AimG:
    max-streak: 12
    vl-for-streak: 2
AimK:
    minimum-level-threshold: 90
AimS:
    buffer: 7
    min-deltaX: 1.0
    max-deltaY: 0.0001
    ratio-threshold: 1000.0
    window-size: 5
```

| 检查 | 设置 | 说明 |
|---|---|---|
| `AimG` | `max-streak` | 存在有效水平转动时，检测连续下压式的极小 pitch 平滑，最多连续多少次 |
| `AimG` | `vl-for-streak` | 连续多少次算违规 |
| `AimK` | `minimum-level-threshold` | 检测窗口内极小旋转过多且平均转动过低的异常平滑模式 |
| `AimS` | `buffer` | 缓冲值 |
| `AimS` | `min-deltaX` / `max-deltaY` | 水平/垂直转动的最小/最大变化量 |
| `AimS` | `ratio-threshold` | yaw 与 pitch 的比值阈值 |
| `AimS` | `window-size` | 检测窗口大小 |

### `AimY` 和 `AimZ`

适用于客户端和服务端均为原生 Java 1.8.x 的 PvP。两项默认开启，分别通过 `AimY.enabled` 和 `AimZ.enabled` 控制。

| 检查 | 判定依据 |
|---|---|
| `AimY` | 检查 yaw 与 pitch 之间约每 20 个客户端刻重复的扰动。多个周期窗口还需由独立的制动片段佐证。 |
| `AimZ` | 比较多个幅度的转向制动和收尾形状，使用平滑曲线拟合筛除常见的平滑转向。 |

对应调试日志通过全局 `debug.aim-y` 和 `debug.aim-z` 控制（默认关闭）。开启后，服务端控制台会记录启用状态变化、AimY 窗口筛选结果和 AimZ 转向片段的攻击配对结果。`attack-window` 中的攻击偏移以转向结束为零，负数表示更早。`/watchneko debug` 用于移动预测调试。

默认处罚组为 `Aim`。

---

## `debug` — 调试日志开关

所有调试日志开关统一收口到 `config.yml` 的 `debug` 配置段（默认全关，`/watchneko reload` 即刻生效；原 JVM 参数 `-Dwatchneko.raycast-shadow-log`、`AimY.debug-log`、`AimZ.debug-log`、`AnalysisA.debug-log`、`debug-pipeline-on-join` 与 `debug-packet-cancel` 已移除）：

```yaml
debug:
    raycast: false
    aim-y: false
    aim-z: false
    analysis-a: false
    pipeline-on-join: false
    packet-cancel: false
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `raycast` | `false` | 打印 Raycast 判定与性能指标日志 |
| `aim-y` | `false` | 打印 `AimY` 启用状态变化与窗口筛选日志 |
| `aim-z` | `false` | 打印 `AimZ` 启用状态变化与制动转向片段的攻击配对日志 |
| `analysis-a` | `false` | 打印 `AnalysisA` 丢样与云端失败信息 |
| `pipeline-on-join` | `false` | 玩家进服时打印 Netty pipeline 注入列表 |
| `packet-cancel` | `false` | 玩家因 `packet-spam-threshold` 被踢时打印堆栈追踪 |

---

## `exploit` — 漏洞缓解

```yaml
exploit:
    allow-sprint-jumping-when-using-elytra: true
    allow-building-on-ghostblocks: true
    distance-to-check-if-ghostblocks: 2
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `allow-sprint-jumping-when-using-elytra` | `true` | 是否允许玩家用鞘翅时疾跑跳跃 |
| `allow-building-on-ghostblocks` | `true` | 遇到幽灵方块时重新同步玩家位置，减少玩家卡在幽灵方块上的情况 |
| `distance-to-check-if-ghostblocks` | `2` | 检查幽灵方块的距离，单位方块 |

幽灵方块指服务端认为那里没方块、客户端认为有，玩家因此卡在半空中。这两个设置只用于缓解这种情况，不参与检测。

---

## AnalysisA — 云端旋转检测

把旋转判定交给云端服务：插件只负责采样与特征提取，云端返回裁决，**是否惩罚仍由本地规则决定**。

**默认关闭**。在你启用并配置好之前，不会向任何地方发送数据。

> ⚠️ 启用后**玩家名会以明文上传到云端**，没有哈希。云端地址填 `http://` 就是明文过网，公网部署请用 `https://`。详见[云端检测接入指南](cloud-detection.md#隐私说明)。

```yaml
AnalysisA:
    cloud:
        enabled: false
        endpoint: "https://cloud.example.com"
        api-key: "你的租户密钥"
        server-id: "survival-1"
        timeout-ms: 2000
    batch-size: 8
    # max-batch-size: 32
    batch-wait-ms: 100
    analysis-window-size: 10
    min-cheat-votes: 8
    max-vote-age-ms: 0
    local-gate-min-energy: 1.25
    quota-cooldown-ms: 30000
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `cloud.enabled` | `false` | 总开关 |
| `cloud.endpoint` | `""` | 云端服务地址 |
| `cloud.api-key` | `""` | 租户 API key，与 `server-id` 一起认证 |
| `cloud.server-id` | `""` | 本服标识，用于按服统计与样本归属 |
| `cloud.timeout-ms` | `2000` | 单次请求超时（毫秒） |
| `batch-size` | `8` | 同服样本达到此数量即可发批。每服最多两个推理请求在途，同一玩家同时最多在一个请求中 |
| `max-batch-size` | 跟随 `batch-size` | 单次推理请求的样本上限。设得更大时，达到发批门槛后可额外等最多 1 ms 聚合突发样本 |
| `batch-wait-ms` | `100` | 通道空闲且样本可发送时，最多凑批的毫秒数。实际取此值和请求超时一半的较小值。`0` 表示一有空闲通道就发送 |
| `analysis-window-size` | `10` | 投票窗口大小 |
| `min-cheat-votes` | `8` | 窗口内至少多少个 cheat-like 裁决才告警 |
| `max-vote-age-ms` | `0` | 投票窗口内最早和最新攻击之间的最大跨度，单位毫秒。`0` 关闭跨度上限。回放可使用 `--max-vote-age-ms` 对齐该设置 |
| `min-vote-rotations` | `0` | 旋转覆盖加权投票所需的不同旋转数。非零时同时检查票数、旋转覆盖和其中的可疑旋转比例。稀疏窗的未录制间隔不计入覆盖。冻结回放可用 `--min-vote-rotations` 对齐该设置 |
| `local-gate-min-energy` | `1.25` | 收到无退避提示的旧式 429 后，允许发送的最低窗口能量 |
| `quota-cooldown-ms` | `30000` | 旧式 429 触发能量过滤的持续时间，单位毫秒 |
| `debug.analysis-a` | `false` | 全局调试开关，打印丢样与云端失败信息 |

云端提供 `Retry-After` 和下一批容量时，插件按本服共享的等待时间与批上限安排推理。等待期间的样本继续受原有推理截止时间约束。

16 窗发批、32 窗封顶的两轮本机压测覆盖 16→64→16 名活跃玩家的流量切换。每名玩家每秒产生 10 个窗口，峰值阶段全部送达，窗口提交到收到裁决的 p95 为 129–159 ms。

### 惩罚

正式云端裁决累加 VL，并按 `mitigate-damage-ms` 减伤。`0` 关闭这条检查的减伤。随包的 `Aim` 组通过 `Analysis` 匹配 `AnalysisA`，由该组的命令决定何时踢人。

### 不告警的情况

- **云端不可达、超时或返回错误**：不告警、不加 VL。
- **云端还没有发布模型**：推理整个不启用，一个推理请求都不发。**录制与样本上传不受影响**。
- **模型的特征维度与本插件不一致**：推理不启用，并在控制台报错；录制仍然可用。

### 采样窗口

窗口以**旋转更新次数**计，不按 tick 也不按时间。玩家不动鼠标时不产生旋转更新，因此窗口跨越的真实时长并不固定。

---

## `AnalysisB` – `AnalysisO` — 启发式瞄准检测

这一族看的是**旋转数据本身的形状**，不预测移动。它们按组件拆成独立检测，因此可以分别调参、分别惩罚。

| 检查 | 抓什么 | 加 VL | 命中后减伤 |
|---|---|---|---|
| `AnalysisB` | 同一战斗目标的旋转统计，以及从不同俯仰反复转到同一固定角度 | 是 | — |
| `AnalysisC` | `AnalysisB` 的 component 分数累积 | **否** | 3500 ms |
| `AnalysisD` | `AnalysisB` 的 interpolation 分数累积 | **否** | 2500 ms |
| `AnalysisE` | 连续旋转增量共享同一个公约数 | **否** | 4000 ms |
| `AnalysisF` | 六十个样本里离群值与重复值都过少 | **否** | 4000 ms |
| `AnalysisG` | 一百个样本里出现重复的增量序列 | 是 | 5000 ms |
| `AnalysisH` | 攻击包附近的孤立大幅 yaw 转动 | 是 | — |
| `AnalysisI` | 增量向量角度连续三次完全相同 | 是 | — |
| `AnalysisJ` | 二十五次旋转窗口的统计量（IQR、z 值、机器人模式、不可能值） | 是 | — |
| `AnalysisK` | `AnalysisJ` 的 IQR 累积 | 是 | — |
| `AnalysisL` | `AnalysisJ` 的 z 值累积 | 是 | 5500 ms |
| `AnalysisM` | 熵稳定性、不同值过少、尖峰模型、随机化缺陷 | 是 | — |
| `AnalysisN` | `AnalysisM` 的熵稳定性和有序双轴变化累积 | **否** | 5000 ms |
| `AnalysisO` | `AnalysisM` 的不同值过少累积 | 是 | 3000 ms |

**减伤只出现在 C/D/E/F/G/L/N/O 上**。`AnalysisB` 的随机化缺陷、`AnalysisH`、`AnalysisI`、`AnalysisJ`、`AnalysisM` 只加 VL、不压低伤害。

`AnalysisC` / `AnalysisD` / `AnalysisK` / `AnalysisL` / `AnalysisN` / `AnalysisO` 没有自己的采样窗口：对应的父检查算出分数超过上限后调用它们。它们在 `punishments.yml` 里各自成组，见下。

```yaml
AnalysisB:
    randomizer-flaw-add-vl: 25
    component-vl-limit: 400
    component-vl-fade: 5
    interpolation-vl-limit: 400
    interpolation-vl-fade: 5
AnalysisC:
    mitigate-damage-ms: 3500
AnalysisD:
    mitigate-damage-ms: 2500
AnalysisE:
    constant1-need-vl: 8
    constant2-need-vl: 6
    constant3-need-vl: 6
    mitigate-damage-ms: 4000
AnalysisF:
    buffer: 2
    mitigate-damage-ms: 4000
AnalysisG:
    buffer: 2.5
    buffer-fade: 0.3
    mitigate-damage-ms: 5000
AnalysisH:
    buffer: 3.0
    ticks-to-reset: 2500
AnalysisJ:
    iqr-vl-limit: 11.0
    zfactor-vl-limit: 7.0
    improbable-vl-limit: 15.0
AnalysisK:
    mitigate-damage-ms: 0
AnalysisL:
    mitigate-damage-ms: 5500
AnalysisM:
    entropy-vl-limit: 30
    distinct-vl-limit: 4.0
    randomizer-vl-limit: 2.5
AnalysisN:
    mitigate-damage-ms: 5000
AnalysisO:
    mitigate-damage-ms: 3000
```

**调参方向**：调高 `need-vl` / `buffer` / `*-vl-limit` 更安静；调高 `randomizer-flaw-add-vl` 或调低上限更敏感。`mitigate-damage-ms` 设为 `0` 表示这个检测只提醒、不压伤害。

### 惩罚组

- `AnalysisB`、`AnalysisG`、`AnalysisH`、`AnalysisI`、`AnalysisJ`、`AnalysisL`、`AnalysisM`、`AnalysisO` 由默认 `Aim` 组里的 `"Analysis"` 匹配项覆盖，与该组其他检测共用阈值。
- `AnalysisC`、`AnalysisD`、`AnalysisE`、`AnalysisF`、`AnalysisK`、`AnalysisN` 被 `!` 从 `Aim` 组剔除，放进 `NoPenalty` 组：只记录、只提醒，永不踢人。

> `Aim` 组内的 `"!AnalysisC"` 会从 `"Analysis"` 的匹配结果中排除 `AnalysisC`，可以写在匹配项前后。

---

## `BadPacketsZ` — 不可能的俯仰角

`BadPacketsZ` 检查俯仰越界以及反复小于已估计鼠标步长的俯仰变化。步长分支使用前后俯仰的实际角差，跳过平滑镜头和碰到俯仰上限的更新。

默认配置把它从 `BadPackets` 组剔除，单独放进 `Invalid` 组：**一次就踢**。

```yaml
Invalid:
    remove-violations-after: 300
    checks:
        - "BadPacketsZ"
    commands:
        - "1:1 [log]"
        - "1:1 [alert]"
        - "1:1 [webhook]"
        - "1:1 [proxy]"
        - "1:0 kick %player% cheating"
```

以后发现其他误报很少的检测，也可以直接加进这个组的 `checks`。

---

## 实验性检查

```yaml
experimental-checks: false
```

| 值 | 效果 |
|---|---|
| `false`（默认） | 由全局开关控制的实验检测处于关闭状态 |
| `true` | 启用由全局开关控制的实验检测 |

实验性检测在提醒里会带一个 `*` 号（符号可以在 `messages.yml` 的 `experimental-symbol` 里改）。

`NoSlowC` 和 `AutoclickerB` 除各自的 `enabled` 外，还要把 `experimental-checks` 设为 `true` 才会运行。

`PacketOrderP` 需要客户端刻结束包。在客户端关闭服务端容器后，如果同一刻再次点击同一个容器，检查会先确认该容器确实已关闭。处罚配置使用匹配 `PacketOrder` 的规则。

`PacketOrderA` 和 `DuplicateRotPlace` 已移除。原生 GUI 可以在一个客户端刻内提交不同类型的点击，正常鼠标输入也可以在不同放置之间产生相同的转向增量。

`AimD` 和 `AimJ` 按检查全名匹配处罚组。随包的 `AimExperimental` 组记录并告警。升级时如果保留原有 `punishments.yml`，可复制该组继续观测。

### `ChestStealer`、`ScaffoldF` 和 `AimX`

三个检查都需要把 `experimental-checks` 设为 `true` 才会运行。启用时，`punishments.yml` 的处罚组需要列出检查全名。随包规则为每项单独记录和告警。 [处罚配置](punishments.md#实验性取物搭桥和转向检查)

| 检查 | 判定依据 |
|---|---|
| `ChestStealer` | 在多个储物容器会话里，玩家通过 Shift 点击或数字键快速、稳定地取出不同槽位的物品，并随即关窗。每次取物需匹配补偿后的窗口、服务端点击事件和物品转移。 |
| `ScaffoldF` | 目标下方和侧边的地形存在空隙，后续方块依附近期已确认放置的方块。结合放置间隔、方向变化、脚下状态与转向量评分。 |
| `AimX` | 持续攻击同一名玩家时，对齐补偿后的目标位置，比较实际水平转向与对准目标所需转向。要求多个采样窗口内的关系稳定。 |

### 连点和旧版输入时序

这些检查需要把 `experimental-checks` 设为 `true` 才会运行。启用时，`punishments.yml` 的处罚组需要列出检查全名。随包的 `InputTiming` 组只记录和告警。 [处罚配置](punishments.md#输入时序检查)

| 检查 | 判定依据 |
|---|---|
| `AutoclickerC` | 在独立窗口内分析战斗挥手间隔的相邻差分与重复上界，并筛除落在原生客户端刻上的节奏。 |
| `AutoclickerD` | 反复开始并取消挖掘同一非瞬挖方块，需有多次缺少主手挥手的证据。 |
| `AutoclickerE` | 持续高速且规律的主手右键。物品使用与方块交互分别取样。 |
| `LegacyItemRelease` | 原生 1.8 及更早连接在已知空闲期间反复发送物品释放动作。 |
| `LegacyEntityActions` | 原生 1.8 及更早客户端在同一 tick 内重复发送相反的冲刺或潜行动作。 |
| `LegacyFastBreak` | 在原生 1.8 及更早连接中，多次在同一客户端刻开始并完成原本需要持续挖掘的方块。 |

> ⚠️ **实验性检测误报率可能较高**。开之前建议先配合 `verbose` 模式观察一段时间。

---

## 移动预测开关

```yaml
exempt-elytra: false
force-stuck-speed: true
force-slow-movement: true
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `exempt-elytra` | `false` | 为 `true` 时，滑翔中的玩家完全不做移动预测 |
| `force-stuck-speed` | `true` | 即使客户端声称没卡住，也按卡住速度模拟 |
| `force-slow-movement` | `true` | 即使客户端声称没被减速，也按减速后的速度模拟 |

这三项是**全局默认值**，插件 API 调用方可以在运行时按玩家覆盖。它们没有对应的游戏内命令。

**需要调整的情况**：

- 装了自定义鞘翅插件（改变滑翔速度），玩家滑翔时频繁被拉回 → 试 `exempt-elytra: true`，代价是滑翔状态下的移动不再被检测。
- 服务器有自定义的蛛网/减速方块，玩家站上去就误判 → 把 `force-stuck-speed` / `force-slow-movement` 关掉，代价是对应的加速类外挂（NoSlow、FastStuck）失去防护。

> ⚠️ 关掉后插件会信任客户端自报的卡住和减速状态，外挂可以伪造这些状态来加速。除非确定是插件冲突，否则别关。

---

## 物品使用重置

```yaml
reset-item-usage-on-item-update: true
reset-item-usage-on-attack: true
reset-item-usage-on-slot-change: true
```

取消有问题的格挡状态。三项分别对应：物品更新时、攻击时、切换快捷栏时。

**没遇到相关问题不要动。**

---

## 数据包限制

```yaml
packet-spam-threshold: 100
transaction-skip-limit: 50
```

| 设置 | 说明 |
|---|---|
| `packet-spam-threshold` | 一秒内取消多少个非法数据包就**踢掉这个玩家** |
| `debug.packet-cancel` | 全局调试开关：玩家因此被踢时，是否打印堆栈追踪 |
| `transaction-skip-limit` | 回复数据包时跳过多少个 tran/pong 就**踢掉这个玩家**；`-1` 关闭 |

有些数据包限制器不计算被反作弊取消的数据包，外挂可以借此刷包。`packet-spam-threshold` 默认 100。

`transaction-skip-limit` 针对的是靠静默丢弃 transaction 来滥用延迟补偿的绕过（例如某些客户端的 lag velocity）。玩家每 80ms 至少收到一个 transaction，所以 50 大约相当于**连续 2–4 秒**的丢包。

> ⚠️ Mojang 客户端在网络卡顿时**确实会乱序**回复 transaction，所以高延迟玩家有被误踢的可能。正常玩家一般不会触发；如果你的服务器延迟普遍很高，或者和别的插件/反作弊混装，建议调高这个值，拿不准就填 `-1` 关掉。

---

## 飞行与鞘翅的延迟限制

```yaml
max-ping-out-of-flying: 1000
max-ping-firework-boost: 1000
```

| 设置 | 说明 |
|---|---|
| `max-ping-out-of-flying` | 被设为非飞行状态的玩家，ping 不能超过这个值（毫秒）。**插件不检查处于飞行状态的玩家**。填 `-1` 关闭 |
| `max-ping-firework-boost` | 限制用鞘翅时烟花加速的延迟。**解决高延迟玩家一个烟花就能一直加速的问题**。填 `-1` 关闭 |

两个都是 `-1` 关闭，默认 1000 毫秒。

---

## `history` — 违规历史子系统

支撑 `/watchneko history` 命令。

```yaml
history:
    enabled: true
    entries-per-page: 15
    server-name: Prison
    database:
        type: SQLITE
        host: localhost
        port: 3306
        database: grim
        username: root
        password: ""
```

| 设置 | 默认 | 说明 |
|---|---|---|
| `enabled` | `true` | 是否启用历史记录。关掉后 `/watchneko history` 会提示「历史子系统已禁用」 |
| `entries-per-page` | `15` | `/watchneko history` 每页显示多少条 |
| `server-name` | `Prison` | 记录里显示的服务器的名字。多个服务器共用一个数据库时用来区分是哪个服记的 |
| `database.type` | `SQLITE` | `SQLITE` = 本地文件存储；`MYSQL` = 外部数据库 |

### 数据库类型选择

| 场景 | 选什么 |
|---|---|
| 单个服务器 | `SQLITE`（默认，零配置） |
| 多个子服想共用一个违规记录 | `MYSQL` |

用 SQLite 时，数据存在 `plugins/WatchNeko/violations.sqlite`。

> ⚠️ **记录只增不减。** `remove-violations-after` 只重置「违规次数」，不删除历史数据库里的记录。跑得久了文件会一直变大，需要你自己定期处理（删文件或写 SQL 清理）。
>
> 想控制体积，可以把 `enabled` 设成 `false` 关掉记录功能。

### MySQL 配置

```yaml
    database:
        type: MYSQL
        host: 127.0.0.1      # 数据库地址
        port: 3306           # 端口
        database: grim       # 数据库名
        username: root       # 用户名
        password: "你的密码"  # 密码
```

> 📌 数据库（例子里的 `grim`）需要**你自己先在 MySQL 里建好**，插件不会替你创建库。

> ⚠️ **改数据库类型必须重启服务器**，`/watchneko reload` 不生效。

---

## 常见调整场景

### 1.8 PvP 服务器想抓更多外挂

```yaml
Reach:
    enable-post-packet: true    # 代价是带宽增加
experimental-checks: true       # 代价是误报可能变多
```

### 玩家总被误拉回

```yaml
Simulation:
    threshold: 0.05             # 从 0.03 放宽
```

还是不行的话，检查玩家是不是用了 OptiFine，把 `threshold` 设成 `0.001`。

### 只观察，不踢人

**只改 [`punishments.yml`](punishments.md)**：把所有带 `kick` 的行删掉。这样插件照常检测、照常提醒，但不会踢人。

> ⚠️ **不要靠「把 `cancelvl` / `setbackvl` 全设成 0」来做到这件事**：**`0` 是最激进的值**（见[方块放置与挖掘](#方块放置与挖掘)的说明）。想关掉取消，得把 `cancelvl` 设成 `-1`；想关掉拉回，得把 `setbackvl` 设成 `-1`。

### 服务器性能吃紧

```yaml
Reach:
    enable-post-packet: false
```

用 `/watchneko perf` 看预测耗时，正常应该在 0.05 毫秒以下。

---

[⬅️ 返回 README](../README.md) · [命令详解](commands.md) · [punishments.yml 详解 ➡️](punishments.md)
