# 云端检测接入指南

云端旋转检测的接入流程：搭服务 → 建租户 → 配插件 → 验证 → 训练出第一个模型。

配置项说明见 [`config.md` 的 AnalysisA 一节](config.md#analysisa--云端旋转检测)。

---

## 工作流程

```
玩家旋转 → 插件采样 → 提取 22 维特征向量 → 上传云端 → 云端返回裁决
                                                          ↓
                                              本地累计 VL，按 punishments.yml 决定是否踢人
```

- **原始数据不出服。** 上传的是归一化后的特征向量，角度、坐标不上传。**玩家名是明文上传的**，见下面的「隐私说明」。
- **判定在云端，惩罚在本地。** 云端只回「cheat-like / legit-like / uncertain」，是否踢人由 `punishments.yml` 里的规则决定。
- **云端不可用时 fail-open。** 超时、报错、不可达都不产生 VL。

---

## 第一步：准备云端服务

### 自己部署

需要一台能被你的 Minecraft 服务器访问到的机器，Python 3.12 或 Docker。

```bash
cd cloud-service
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python run.py
```

首次启动会**自动生成** `config.yaml` 并打印管理员密码：

```
WARNING 已生成配置文件 .../cloud-service/config.yaml
WARNING 管理员账号 admin，密码 7kR2xQ9mZpL4vN8sT1wY
WARNING 请修改密码后重启；该密码只在这里和配置文件里出现。
```

把密码记下来，然后访问 `http://<你的机器>:8000/admin/` 登录。

部署细节（systemd、MCSManager、反向代理、LightGBM 后端）见 [`cloud-service/README.md`](../cloud-service/README.md)。

### 用别人搭好的

向服务提供者要两样东西：**服务地址**和**租户 API key**。后面的步骤从第二步开始。

---

## 第二步：在控制台建租户

登录控制台 → 左侧 **租户** → **新建租户**：

| 字段 | 填什么 | 说明 |
|---|---|---|
| 租户 ID | 任意，如 `survival` | 只是个名字 |
| server-id | 你的服务器标识，如 `survival-1` | **要和插件里填的一致**。留空表示任意 server-id 都放行 |
| 配额 | 样本/分钟，**填 0 = 不限** | 见下方配额说明 |

点「创建」后弹窗显示 API key，格式是 `wnk_` 开头的一长串。

> ⚠️ **这个 key 只显示这一次。** 数据库里只存它的 SHA-256 摘要，关掉弹窗就再也拿不回来。复制不了就点一下密钥文本全选再 Ctrl+C。真丢了只能「轮换密钥」换一个新的，旧 key 会立刻失效。

### 配额

配额是**样本数/分钟**，按租户算。一个租户挂多个服务器时它们共享这个额度。

- 一个玩家在战斗中大约每秒产生 1–2 个样本窗口，稳态下每玩家每分钟几十个样本
- 50 人在线的服务器，建议从 `6000` 起
- 不确定就填 `0`（不限），跑一段时间后在仪表盘看实际用量再收紧

超额时云端返回 `429`，插件会进入冷却：只发送能量高的窗口，静止玩家不占用额度。冷却期间检测灵敏度会下降。

---

## 第三步：配置插件

编辑 `plugins/WatchNeko/config.yml`，找到 `AnalysisA:` 块：

```yaml
AnalysisA:
    cloud:
        enabled: true                                # 默认 false，必须改
        endpoint: "http://45.138.70.202:8000"        # 只填到端口，不带路径
        api-key: "wnk_..."                           # 第二步拿到的
        server-id: "survival-1"                      # 和租户里填的一致
        timeout-ms: 2000
    batch-size: 8
    analysis-window-size: 10
    min-cheat-votes: 8
    local-gate-min-energy: 1.25
    quota-cooldown-ms: 30000
```
同时在 `AnalysisA:` 下设置 `debug: true`（调试期开着，稳定后关掉）。

**`endpoint` 只填到端口。** `/v1/inference`、`/v1/model` 这些路径由插件自己拼。带不带末尾斜杠都一样。

然后重载：

```
/watchneko reload
```

权限是 `watchneko.reload`。

---

## 第四步：验证连通

看服务器控制台。**成功时没有任何输出**：`AnalysisA` 拉取一次模型元数据，然后进入等待。

**失败**时每 30 秒刷一条：

```
[ERROR]: [WatchNeko] AnalysisA could not reach the cloud; detection stays disabled:
  cc.watchneko.cloud.CloudContractException: model metadata answered 401:
  {"detail":"unknown or revoked credentials"}
```

按这个表排查：

| 报错 | 原因 |
|---|---|
| `answered 401` | `api-key` 或 `server-id` 不对。最常见的是把**控制台管理员密码**当成 API key 填进去了。管理员密码是登录网页用的，API key 是 `wnk_` 开头的那串 |
| `answered 403` | key 认得，但 `server-id` 不在该租户的 servers 列表里 |
| `answered 404` + `no_model` | 云端还没发布模型，属于正常冷启动，见第五步。此时录制仍然可用 |
| `Connection refused` / `timed out` | 网络不通，或 `endpoint` 写错 |
| `enabled but endpoint, api-key or server-id is missing` | 三个必填项有空值 |

云端侧的确认方法：控制台仪表盘看 **请求数** 是否在涨，**租户** 页看「最近使用」时间。

---

## 第五步：训练出第一个模型

**冷启动期间推理检测不会启用，但录制和上传仍可用。** 已认证的 `404 no_model` 表示服务可达且密钥有效；上传的标注样本可用于训练第一个模型。

训练流程：

**1. 录制作弊样本**

找一个明确的作弊客户端，或者用测试账号，进服后：

```
/watchneko record start <玩家> cheat
```

让它跑 30 秒到 2 分钟，尽量包含真实战斗中的瞄准行为，然后：

```
/watchneko record stop <玩家> upload
```

**2. 录制正常样本**

同样的流程，标 `legit`，找几个不同类型的玩家（PVP 强的、新手、用手柄的）。

**3. 检查数据集**

控制台 → **数据集** → 确认「样本」数量够、`cheat` 和 `legit` **两类都有**。只有一类时状态显示「缺一类」，不可训练。

**4. 发布模型**

控制台 → **仪表盘** → **立即重训**。

训练完成后，在控制台的「模型」页查看该租户和协议版本的旁路候选。默认后端为 `logistic`，也可用 `training.trainer: lightgbm`。完成回放评估后，在相应租户的候选行点击「发布」。已有发布在云端重启时自动恢复。

V1 使用 22 维转头特征。要采集和测试增加转幅与帧间隔的 V2，可将 `AnalysisA.cloud.protocol-version` 设为 `2` 并保留 `mode: auto`。这会旁路运行候选模型。发布并验证候选后，在目标游戏服将 `mode` 设为 `active`。不同协议的录制分开训练。

**5. 确认生效**

- 模型页显示该租户和协议的当前模型
- 插件侧的 `401`/`404` 日志停止
- 请求数开始随在线玩家增长

---

## 第六步：调阈值

模型发布后，两个地方控制灵敏度：

### 本地投票（`config.yml`）

```yaml
analysis-window-size: 10    # 累计多少个样本裁决后开始判断
min-cheat-votes: 8          # 其中至少多少个 cheat-like 才告警
```

默认是 10 个裁决里 8 个判为作弊。**误报多就调高** `min-cheat-votes`（最高到 10），**漏报多就调低**（比如 6 或 7）。

### 惩罚（`punishments.yml`）

`AnalysisA` 默认由 `Aim` 组匹配：

```yaml
Aim:
    remove-violations-after: 300
    checks:
        - "Aim"
        - "Analysis"
        - "!AnalysisC"
        - "!AnalysisD"
        - "!AnalysisE"
        - "!AnalysisF"
        - "!AnalysisK"
        - "!AnalysisN"
    commands:
        - "1:1 [log]"
        - "3:3 [alert]"
        - "3:3 [webhook]"
        - "3:3 [proxy]"
        - "15:0 kick %player% cheating"
```

`15:0 kick` 表示该组累计 15 个 VL 时踢人。300 秒内没有新 VL 会自动衰减。

想单独给 `AnalysisA` 设阈值或只观察不踢人，可在 `Aim` 组的 `checks` 中加上 `"!AnalysisA"`，再为 `AnalysisA` 新建一个独立处罚组。

---

## 常见问题

### 检测没有反应

按顺序确认：

1. `cloud.enabled` 为 `true`
2. 控制台里有租户，key 以 `wnk_` 开头
3. 插件控制台没有 30 秒一次的 ERROR
4. 云端「当前模型」不是「无」；为「无」表示还没训练，检测本来就不启用（**此时录制不受影响**）
5. 开启 `AnalysisA.debug: true` 后查看有没有样本被丢

### 一直报 401

通常是 `api-key` 填错了。这里要的是创建租户时弹窗里那串 `wnk_...`，不是控制台登录密码。丢了就轮换。

### 样本上传了但数据集是「缺一类」

只录了 `cheat` 或只录了 `legit`。两类都要有，而且都要有足够数量。

### 误报太多

先调高 `min-cheat-votes`，再看 `local-gate-min-energy`。误报集中在静止玩家身上时，提高 `local-gate-min-energy` 让低能量窗口在配额紧张时不上传。

### 关闭检测

```yaml
AnalysisA:
    cloud:
        enabled: false
```

改完 `/watchneko reload`。已上传的数据不受影响，随时可以重新打开。

### 玩家要求删除自己的数据

控制台 → **上传记录**，按玩家名找到那次上传并撤销；或直接调 `DELETE /v1/samples/{玩家名}` 删除该玩家的全部样本（只影响你自己租户的数据）。

---

## 隐私说明

| 数据 | 是否上传 |
|---|---|
| 22 维归一化特征向量 | ✅ 上传 |
| **玩家名（明文）** | ✅ 上传 |
| 玩家 UUID | ❌ |
| 视角角度、坐标 | ❌ |
| 聊天、IP | ❌ |

玩家名会以明文存储和显示，任何能访问云端服务或管理台的人都能看到谁在什么时候玩过以及对应的操作特征。使用 `http://` 时，传输内容也未加密。**公网部署请使用 HTTPS 或走内网。** 相同玩家名会跨租户关联。字段和数据处理细节见[契约中的玩家标识说明](../contract/README.md#玩家标识)。

管理台 → **上传记录** 里可以按名字看到每次上传包含哪些玩家，并**撤销某一次上传**：该批样本会被删除，下一次训练就不会再用到它们。已经训练好的模型不受影响（要回滚模型请用「模型」页）。

撤销记录会留在列表里（样本数显示为 0），并且**仍然记得这批是谁的**。如果同一会话后来又上传了新样本，那次上传会重新变成可撤销；样本已经被保留期清空的上传也能点「标记已撤销」，只是不删任何东西。

样本默认保留 90 天（`config.yaml` 的 `database.retention_days`），由重训周期顺带清理。

---

[⬅️ 返回 README](../README.md) · [config.yml 详解](config.md) · [云端服务部署](../cloud-service/README.md)
