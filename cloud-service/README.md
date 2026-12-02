# 云端检测服务

WatchNeko 云端旋转检测的后端。接收插件上传的特征向量，返回裁决；同时负责样本存储、数据集版本、模型训练、发布与回滚，以及一个管理控制台。

插件侧怎么接进来，见 [`docs/cloud-detection.md`](../docs/cloud-detection.md)。

---

## 跑起来

```bash
cd cloud-service
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python run.py
```

首次启动**自动生成 `config.yaml`** 并打印管理员密码：

```
WARNING 已生成配置文件 /opt/watchneko-cloud-analysis/config.yaml
WARNING 管理员账号 admin，密码 7kR2xQ9mZpL4vN8sT1wY
WARNING 请修改密码后重启；该密码只在这里和配置文件里出现。
```

然后访问 `http://<host>:8000/admin/`。

需要 Python 3.12+。Linux 下 `lightgbm` 开箱可用；macOS 需要额外的 OpenMP 运行时，见[训练后端](#训练后端)。

---

## 配置

**没有环境变量。** 服务读取一个 YAML 文件，**首次启动时自动生成**，之后不再覆盖——改完重启生效。

```bash
.venv/bin/python run.py                      # 默认读 ./config.yaml
.venv/bin/python run.py --config /etc/wn.yaml
```

生成的文件每一项都带注释：

```yaml
server:
  host: 0.0.0.0
  port: 8000

admin:
  username: admin
  password: "首次生成时随机产生"      # 请改成你自己的
  secret: "会话签名密钥"              # 改动会让所有登录会话失效
  session_hours: 8

database:
  path: watchneko.db                 # 相对路径以本文件所在目录为准
  retention_days: 90

quota:
  samples_per_minute: 6000           # 新租户的默认配额；0 表示不限

training:
  trainer: logistic                  # logistic | lightgbm
  interval_seconds: 3600             # 设为 0 关闭自动重训
```

删掉任意一项会退回默认值；`port: 0` 这类非法值会在启动时报错并指出是哪一项。

**`config.yaml` 与数据库都不进版本库**（已在 `.gitignore` 里）——前者含明文密码。

Docker 下整份配置和数据都在一个卷里：

```bash
docker compose up -d          # 首次启动在 /data/config.yaml 生成配置
docker compose logs cloud     # 这里能看到生成的管理员密码
```

---

## 管理控制台

`http://<host>:8000/admin/`

**每个视图是一个独立文档，不是单页应用。**

| URL | 内容 |
| --- | --- |
| `/admin/login` | 登录 |
| `/admin/dashboard` | 五类指标、裁决分布、模型操作 |
| `/admin/tenants` | 租户增删改查、密钥轮换/吊销 |
| `/admin/datasets` | 每个租户的数据集版本与可训练状态 |
| `/admin/models` | 模型历史、回滚状态 |

外壳（导航栏、顶栏）只在 `templates/base.html` 里写一次，四个视图 `{% extends %}` 它。

**会话守卫在服务端**：未登录请求 `/admin/tenants` 拿到的是 303 重定向，页面标记根本不会发到浏览器。

界面用 Material Design 3 的 token 层手写，无构建步骤，由 FastAPI 直接托管静态文件。跟随系统亮/暗主题。

### 两种凭据是分开的

| 凭据 | 谁用 | 能做什么 |
| --- | --- | --- |
| 租户 API key（`wnk_` 开头） | 插件 | 上传样本、请求裁决 |
| 管理员登录 | 人 | 改租户、轮换密钥、回滚模型 |

插件手里的 key 不能开控制台——否则一个被攻破的服务器就能吊销所有租户。

### 密钥的生命周期

租户与密钥存在 SQLite 的 `tenants` 表里，密钥**只存 SHA-256 摘要**，明文仅在创建或轮换时显示一次。所以界面上有「复制」按钮，关掉对话框就再也拿不到——这是设计，不是缺陷。

轮换会**立即**让旧 key 失效，没有重叠期。正在用旧 key 的服务器会立刻开始 401，轮换确认框里写明了这一点。

### 配额

按**样本数/分钟**计，按租户算。一个租户挂多个服务器时它们共享额度。

- `0` = 不限
- 新建租户不填时，用 `config.yaml` 的 `quota.samples_per_minute`
- 超额返回 `429` 并建议等待时间与下一批容量。插件按同服共享的退避时间发送后续批次

在控制台的租户页随时可以改单个租户的配额。

一次 Java HTTP 负载对照使用 4 名模拟玩家，在 5 秒内提交 400 个窗口。配额窗口缩为 2 秒以观察多轮恢复，推理截止时间设为 1.5 秒，常规发批门槛为 4，单批上限为 8。等待队列结束后，12 窗配额场景的 429 从 209 次降到 7 次，收到的裁决从 36 条升到 47 条。3 窗配额场景中，原先的 100 次请求都收到 429。按服务端容量缩批、退避和轮换后，9 次请求中有 5 次收到 429，4 名玩家各收到 3 条裁决。 [配额契约](../contract/README.md#1-推理--post-v1inference)

配额暂停期间，若同一玩家的队列已满，仍能等到恢复的新窗口会替换该玩家最早排队的窗口。恢复时按队列顺序提交，窗口继续使用各自原定的截止时间。沿用上述负载交替运行两种策略各四轮，统计至队列清空。

| 两秒配额 | 原队列及时裁决 | 保留较新窗口后 | 原队列在途过期合计 | 保留较新窗口后的在途过期合计 |
| --- | ---: | ---: | ---: | ---: |
| 12 | 44–47 | 45–47 | 6 | 3 |
| 3 | 6–12 | 12 | 9 | 0 |

配额为 3 时，两种策略的服务端每轮都接收 12 个窗口并返回 5 次 429。保留较新窗口后，四轮中每位玩家都收到 3 条及时裁决。对应的固定 5 ms 往返回放也得到 12 条及时裁决和 5 次 429。配额为 12 时，固定往返回放获得 47 条裁决和 7 次 429，保留窗口策略的 Java 实测获得 45–47 条裁决和 5–6 次 429。

在同一提交序列上，将每条裁决固定为可疑，保留现有的 10 条投票窗口。错峰提交的四名模拟玩家都能形成有效投票，配额从不限降至 12 后，首个窗口就绪到首告警的 p95 从约 0.47 秒升至 6.22 秒。同步提交的场景中，配额从不限降至 3 后，能凑满投票的玩家从 4 人降到 0 人。 [固定往返对照](benchmarks/rotation_models.py)

用分钟配额回放 120 秒。64 名玩家每人每秒产生 10 个窗口，固定往返为 65 ms，按每秒的起点检查每位玩家随后 30 秒是否收到至少 10 条新裁决。最长间隔在 120 秒观测范围内计算。均匀提交使用固定人口和每人 700 ms 的间隔。按提交率配置时，配额为每分钟 38,400 个窗口。 [分钟配额基准](benchmarks/rotation_models.py)

| 提交方式 | 送达窗口 | 最长单玩家裁决间隔 | 30 秒内凑满投票 | 凑满者耗时 p95 |
| --- | ---: | ---: | ---: | ---: |
| 不限配额 | 76,800 | 0.179 秒 | 5,824/5,824 | 1.08 秒 |
| 默认配额，全部提交 | 12,056 | 51.52 秒 | 2,944/5,824 | 27.42 秒 |
| 默认配额，均匀提交 | 11,008 | 0.70 秒 | 5,824/5,824 | 7.05 秒 |
| 按提交率配置配额 | 76,775 | 0.26 秒 | 5,824/5,824 | 1.08 秒 |

Java HTTP 实测让两个独立租户同时运行 120 秒。每个租户通过一个批处理器模拟 64 名玩家，使用相同的 16/32 批量配置和 25 ms 凑批上限。服务端额外等待 55 ms 再发送每条 HTTP 响应，使用固定模型裁决。按提交率配置配额后，30 秒内凑齐投票的比例为 100%，最长裁决间隔为 0.312 秒。

| 每分钟配额 | 及时裁决 | HTTP 429 | 最长单玩家裁决间隔 | 30 秒内凑满投票 | 凑满者耗时 p95 | 窗口送达 p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 6,000 | 12,540/76,800 | 26 | 51.522 秒 | 2,895/5,824 | 27.52 秒 | 1,883 ms |
| 38,400 | 76,728/76,800 | 3 | 0.312 秒 | 5,824/5,824 | 1.09 秒 | 119 ms |

历史分数回放显示均匀提交会损失有效证据。用同一分段差分 L2 模型、每名玩家 700 ms 的最短间隔和固定阈值，Huzuni 每折检出从 1–3/5 降至 0/5，Python 从 2–3/3 降至 1/3。重新用限频后的正常组校准，Huzuni 仍为 0/5。均匀提交保留在离线对照中。 [历史分数回放](benchmarks/rotation_transfer.py)

---

## 训练后端

`available_trainers()` 探测可用后端：

| 后端 | 依赖 | 说明 |
| --- | --- | --- |
| `logistic` | 无 | 纯 Python 批量梯度下降，确定性，永远可用 |
| `lightgbm` | `lightgbm` + `scikit-learn` | 梯度提升树；`deterministic=True`、`force_row_wise=True` |

在 `config.yaml` 的 `training.trainer` 里选，默认 `logistic`。两者产出的模型**都可服务**：`predictor_from_artifact` 能从各自产物重建打分器（logistic 从权重，LightGBM 从 booster 模型字符串）。这一点很关键——模型若无法加载，发布与回滚就只是摆设。

### macOS 上的 libomp

LightGBM 需要平台 OpenMP 运行时。Docker 镜像已安装 Linux 的 `libgomp1`。macOS 缺少 `libomp` 时，`import lightgbm` 会报 `Library not loaded: @rpath/libomp.dylib`。

macOS 上有两条路：

1. `brew install libomp` —— 需要能写 `/usr/local`。
2. 写不了 `/usr/local` 时，把 conda-forge 的 `llvm-openmp` 取进 venv 并给 LightGBM 的 dylib 加 rpath：

```bash
curl -sL https://conda.anaconda.org/conda-forge/osx-64/llvm-openmp-23.1.4-h8c1e6b9_0.conda -o /tmp/lo.conda
mkdir -p /tmp/lo && cd /tmp/lo && unzip -q ../lo.conda && tar --zstd -xf pkg-*.tar.zst

LGB=.venv/lib/python3.14/site-packages/lightgbm/lib/lib_lightgbm.dylib
mkdir -p .venv/lib/libomp-runtime
cp /tmp/lo/lib/libomp.dylib .venv/lib/libomp-runtime/
install_name_tool -add_rpath "$PWD/.venv/lib/libomp-runtime" "$LGB"
codesign --force --sign - "$LGB"          # install_name_tool 会破坏签名
```

---

## 训练与发布

服务按租户和协议版本管理模型。定时重训或控制台的「立即重训」会将变化的数据集训练成**旁路候选**。模型页可导入回放训练产物、发布候选和回滚。分配共享模型时，通过管理员接口 `POST /admin/api/models/promote` 指定 `tenant_id`、`feature_version`、`model_id` 和可选的 `source_tenant`。共享指派固定使用来源租户当时已发布的模型。

SQLite 保存候选、正式版本和发布记录，服务启动时恢复已发布模型。旧库升级后，先用历史样本按租户重训并发布 V1 候选。该租户缺少可用版本时会收到 `404 no_model`，仍可上传录制样本。将 `training.interval_seconds` 设为 `0` 可关闭启动自动重训，控制台仍可手动重训。

使用文件数据库时，定时和手动重训共用一个按需启动的训练进程。它以只读方式读取训练快照，完成解码和拟合后，将候选交回服务进程校验并写入 SQLite。服务启动时尝试启用 SQLite WAL，让读取训练快照和推理侧的租户写入可以并行。训练进程异常退出时，当前作业记录错误，下次训练会启用新的进程。

文件库按租户和协议维护训练数据修订号。录制追加时每个成功写入的批次更新一次，重复上传不会推进修订号。撤回、按玩家删除和保留期清理会推进受影响的数据修订号。训练进程在同一个只读事务中取得修订号和样本行。服务按训练器保存已经检查完毕的修订号，候选产物与对应检查记录一起提交。重启后可直接跳过该训练器已检查的修订。拟合期间写入的下一版数据会进入后续周期。

评分阈值随模型发布，投票参数由游戏服控制。推理健康指标按租户、协议、部署版本和旁路状态统计。达到健康判据且有早期发布可恢复时，定时重训会回滚该租户的版本。手动回滚也在模型页操作。

### 回放和候选训练

用游戏服命令录制正常与作弊片段，再通过 `record stop <玩家> save` 导出回放。在同一份清单里为同一对局中的录制填写同一个 `match_id`。省略 `intervals` 时沿用录制时的标签，填写数组可以指定复核后的有标签片段，填写空数组 `[]` 代表整条录制待复核。 [录制说明](../docs/commands.md#watchneko-record-start-replay)

```json
{
  "recordings": [
    {"path": "rs-example.json", "match_id": "match-1", "cheat_type": "aim"},
    {"path": "rs-other.json", "match_id": "match-2", "intervals": [
      {"start_ms": 0, "end_ms": 12000, "label": "legit"}
    ]}
  ]
}
```

在 `cloud-service` 目录运行以下命令。常规分组需要足够多的独立玩家与对局，使训练、校准和测试分别有两类样本。相连的玩家和对局留在同一个集合。

```sh
python -m app.replay --manifest manifest.json --out evaluation
python -m app.replay --legacy-db watchneko.db --tenant training-tenant --out evaluation/legacy
```

第一条命令输出候选模型、选定架构的 `selected-model.json` 和 `report.json`。回放按攻击时序模拟凑批和计票，报告包含正常战斗时长、每千小时误报、分标签覆盖、分作弊类型检出及首次告警延迟。第二条命令以只读方式评估历史 V1 SQLite 样本，输出窗口级结果。

#### 待复核对局清单

从 `cloud-service` 目录调用一次，每次输入同一局的全部回放文件。命令将同一个 `server_id` 和 `match_id` 写入各视角，把各条原始录制的会话 ID 写入 `source_id`，并留空 `intervals`。复核后把对应区间与标签填入 `intervals`，再把同一局条目一起放到校准或测试清单。派生录制沿用原始 `source_id`。合并清单到其他目录时，按新清单的位置填写 `path`。

```powershell
python -m benchmarks.replay_review_manifest --server-id pvp-a --match-id pvp-a-001 --out match-001.pending.json ../recordings/first-view.json ../recordings/second-view.json
```

带自动对局 ID 的录制可直接生成待复核清单。原始文件包含多场时，清单在同一条录制中保留全部 `match_ids`。评估按玩家、录制和所有已知对局分组，同一份录制跨场时会把关联的对局留在同一组。

```powershell
python -m benchmarks.replay_review_manifest --out session.pending.json ../recordings/first-view.json ../recordings/second-view.json
```

### 时间留出与冻结模型复验

清单条目可用 `source_id` 标记同一原始录制派生的片段，使它们进入同一连通组。用 `recorded_at` 填写带时区的 ISO-8601 录制起始时间。启用时间留出时，测试使用切点及以后开始的录制，开发组内的录制均不晚于切点结束。跨越切点的录制和缺少时间的录制会在报告中计数。可叠加 `--holdout-server` 和 `--holdout-cheat-type`，联合留出按后期目标服务器计量，开发组排除该服及目标类型。

```sh
python -m app.replay --manifest dated-manifest.json --out evaluation \
  --holdout-since 2026-11-29T00:00:00Z --holdout-server new-server
```

冻结复验读取已有产物及其阈值，对测试清单的整个连接做连续回放。候选和可选基线使用相同的录制、默认 8/10 投票规则及指定的传输参数。报告包含两份产物的 SHA-256、阈值、误报预算实证和配对差值。可重复传入用过的参考清单，按会话、玩家、对局、来源 ID 和旋转攻击事件摘要核对重叠。缺少参考清单时，独立性状态为 `reference_not_supplied`。结果写入 `frozen-report.json`。

```sh
python -m app.replay --manifest future-test.json --out evaluation/frozen \
  --frozen-model evaluation/selected-model.json \
  --frozen-baseline evaluation/v2-temporal-shape-family-balanced.json \
  --reference-manifest dated-manifest.json --inference-rtt-ms 65
```

### 连续回放和校准

在训练数据中，每个特征窗口完整落在对应的标注区间内。回放在整个录制连接段内取窗、评分和计票，并从支持告警的攻击归属计算检出与误报。正常锚点触发的告警若有已标注的作弊证据，则计入相应作弊片段的检出和延迟。缺少这类证据时，正常锚点告警计入保守误报预算，报告注明涉及未标注或跨标签窗口的情况。

`runs` 中候选的 `calibration` 和选定模型的 `test` 使用连续连接指标。`labelled_intervals` 保存隔离标注片段的对照。模型选择在训练折内使用连续回放。在独立校准组遍历投票触发及告警归属的变化边界，在观测误报预算内选取运行点，再进入最终留出测试。

在运行前用 `--baseline-architecture` 指定对照架构，可以在相同留出连接上配对比较它与选定候选。两组在同一独立校准集上分别设定并冻结阈值，`paired_test_comparison` 给出候选减基线的差值。报告包括 30 秒玩家等权召回、每千小时误报、30 秒截断的玩家等权平均等待时间，以及两组均在 30 秒内检出的片段中首告警 p95 的差值。截断等待时间把未检出和超出 30 秒的片段计为 30 秒。

```sh
python -m app.replay --manifest manifest.json --out evaluation/paired \
  --holdout-server test-server --baseline-architecture v2-temporal-logistic
```

区间通过玩家、对局和录制连通分组进行 1,000 次配对重抽样。各组在两个模型中一同抽取。报告标记支持该指标的分组数和有效抽样次数。分组不足或重抽样差值相同时提供点估计与对应状态。已知服务器数量单独列出，用于核对留出范围。

连续校准适用于 8/10 和十窗均值。满足观测误报预算时，依次比较 30 秒玩家等权召回、误报率、首告警 p95 和阈值。越过某个证据分数时，已经满足投票条件的告警也可能改变标注归属。搜索包含这些边界，按连接更新受到影响的告警，并应用投票重置和正常告警冷却。 [校准实现](app/replay.py) · [穷举对照](tests/test_replay.py)

`optimal_cutoff_band` 报告校准召回、误报数和首告警 p95 并列最优时，最宽的连续阈值区间及其中点。区间左开右闭。多个不相连的区间可能并列最优，`highest_cutoff` 给出回放选用的最高最优阈值。

可在回放中加入预估的往返时间、超时、发批门槛、单批上限、凑批等待上限和租户配额。

```sh
python -m app.replay --manifest manifest.json --out evaluation \
  --inference-rtt-ms 65 --inference-timeout-ms 2000 \
  --inference-batch-size 16 --inference-max-batch-size 32 --inference-batch-wait-ms 25 \
  --inference-quota-samples 6000
```

指定传输参数后，连续回放按录制连接段模拟有界轮转队列和两条在途通道。新录制中的 `window_ready` 事件提供游戏服实际纳入采样的窗口及就绪时间，旧录制从旋转事件推算。显式传入 `--inference-timeout-ms` 会按指定时限重算采样窗口，并将该时限用于推理请求。录制进入下一连接段后，旧段到达的裁决计为丢弃。超时或被拒绝的窗口仍计入覆盖率分母。

`--inference-quota-samples` 默认为 `0`，表示不限额。配额按 60 秒滑窗记账，可在受控实验中用 `--inference-quota-window-seconds` 缩短。每个录制连接段从空配额开始，隔离标注的对照按片段重置。回放在模拟发批时记账，收到 429 后才退避。报告区分服务端接收、实际送达、HTTP 429、暂停拒收、队列替换和超时，并统计分标签的完整投票窗口。

[AnalysisA 机器学习研究归档](../docs/analysis-a-research-archive.md) 记录离线实验、候选和后续验证条件。

---

## 部署

`deploy.sh` 把「本地测试通过才上线」写成了代码，而不是靠记性：

```bash
./deploy.sh root@<host> /opt/watchneko-cloud-analysis            # 部署
./deploy.sh root@<host> /opt/watchneko-cloud-analysis --check    # 只核对，不上传

SSH_PORT=46011 ./deploy.sh root@<host> /opt/watchneko-cloud-analysis
SSH_EXTRA_OPTS="-o StrictHostKeyChecking=accept-new" ./deploy.sh ...
```

四步，任何一步失败即中止：

1. **跑测试** —— 不过就不发一个字节
2. 计算本地代码指纹
3. 上传（`.venv`、`config.yaml`、数据库、`tests/` 都不进包）
4. 重算服务器指纹逐文件比对 —— 不一致即报错

主机密钥的信任策略刻意不写死在脚本里，用 `SSH_EXTRA_OPTS` 由你的机器决定。认证走你的 ssh 配置，密码不进仓库。

### MCSManager

实例类型选**应用实例**，启动命令：

```
bash /opt/watchneko-cloud-analysis/start.sh
```

`start.sh` 用 `BASH_SOURCE` 推导自身目录，不硬编码路径——MCSManager 会把工作目录设成实例目录，相对路径在那儿会指错地方。它也 `exec` 掉 shell，SIGTERM 才能直达 uvicorn 完成优雅关闭。

### 反向代理

控制台是明文 HTTP，**管理员密码和 API key 会明文过网**。公网部署前必须有 TLS 终止：

```nginx
location /admin/ {
    proxy_pass http://127.0.0.1:8000;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-Proto $scheme;
}
```

配好后把 `config.yaml` 的 `server.host` 改成 `127.0.0.1`，8000 端口就不再对外。

顺带一提：控制台的「复制密钥」按钮在非安全上下文里拿不到 `navigator.clipboard`，代码有降级（`execCommand` → 自动选中文本），但套上 HTTPS 才是根治。

---

## 运维

### 备份

两样东西值得备份，都在 `config.yaml` 所在目录：

| 文件 | 内容 | 丢了会怎样 |
| --- | --- | --- |
| `config.yaml` | 管理员密码、会话密钥、数据库路径 | 控制台登不进去（可重新生成，但密码变了） |
| `watchneko.db` | 租户、密钥摘要、样本、录制会话 | **租户全部消失**，插件立刻 401 |

```bash
systemctl stop watchneko     # 或 MCSManager 里停止实例
cp config.yaml watchneko.db /backup/
```

数据库是 SQLite，停服后复制即可。热备份请用 `sqlite3 watchneko.db ".backup /backup/wn.db"`。

### 升级

```bash
./deploy.sh <target> <dir>          # 代码
<dir>/.venv/bin/pip install -r <dir>/requirements.txt   # 依赖有变动时
# 在 MCSManager 里重启实例
```

依赖没变时只需要前者加重启。

### 观测

`GET /metrics`，Prometheus 文本格式，**不需要认证**（不含玩家数据）。主要指标：

| 指标 | 含义 |
| --- | --- |
| `watchneko_samples_total` | 各租户收到的样本数 |
| `watchneko_verdicts_total` | 按裁决类别计数 |
| `watchneko_requests_total` | 请求数 |
| `watchneko_errors_total` | 错误数 |
| `watchneko_model_id` | 当前模型 |
| `watchneko_queue_backlog` | 尚未被训练到的样本 |

`/metrics` 不认证是有意的：给运维 scraper 加 tenant key 只会让密钥多存在一个地方。

### 排错

| 现象 | 排查 |
| --- | --- |
| 控制台打不开 | 8000 是否监听、云厂商安全组是否放行 |
| 插件一直 401 | 租户不存在、密钥被轮换、`server-id` 不在租户的 servers 列表里 |
| 插件一直 404 `no_model` | 检查该租户、协议和旁路模式是否存在对应模型 |
| 数据集显示「缺一类」 | 只录了 cheat 或只录了 legit，训练需要两类都有 |
| 重训后模型没变 | 重训生成旁路候选。在模型页查看候选和发布记录 |
| 想登出所有会话 | 改 `config.yaml` 的 `admin.secret` 并重启 |

---

## 有意保留的限制

- 训练数据按租户和协议版本组织。周期作业逐个作用域训练旁路候选，共享模型由管理员按作用域指派。
- **回滚不会删除任何东西**：历史只前进指针。
- **`/metrics` 不做认证**：见上。
- **没有登录限速**：暴力破解无防护，公网暴露前建议在代理层加限流。
- V1 接收 22 维特征，V2 接收 34 维特征。扩展传输特征时需要同步插件、契约和模型。

---

## 开发参考

### 模块

```
app/
  main.py       三个契约端点 + /metrics；create_app 只接受注入，不自己造依赖
  console.py    控制台页面路由（服务端会话守卫）
  templates/    每视图一个文档 + 共用外壳 base.html
  static/       md3.css、console.js、page-*.js
  schemas.py    线上形状（pydantic），未知字段一律拒绝
  auth.py       租户认证；401（不知道你是谁）与 403（知道但无权）分开
  tenants.py    租户表；密钥只存摘要，轮换与吊销
  admin_auth.py 管理员会话（HMAC 签名，无状态）
  admin_api.py  控制台调用的管理 API
  quota.py      按样本数计的滑动窗口，全有或全无；0 表示不限
  store.py      SQLite 双表（录制会话 + 样本），按租户隔离，保留期、上传记录与撤销、按玩家名删除
  dataset.py    按内容寻址的数据集快照
  train.py      可插拔训练后端；阈值随模型推导
  publish.py    发布历史与回滚；健康判据
  ops.py        一个周期：清理 → 判断 → 重训 → 发布
  scheduler.py  周期驱动 + 让服务跟随发布切换模型
  metrics.py    五类指标的 Prometheus 文本输出
  config.py     YAML 配置的读取与首次生成
  serve.py      组合根
```

线上契约见 [`contract/README.md`](../contract/README.md)，两侧测试读同一批 fixture。

### 跑测试

```bash
.venv/bin/python -m pytest
```
