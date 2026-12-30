## Agent skills

### Issue tracker

Issues and specs live as GitHub issues in `jiuxian1337/WatchNeko`, driven with the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Five canonical triage roles map to same-named GitHub labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

本仓库不维护 `GLOSSARY.md` 与 `docs/adr/`：面向用户的文档在 `docs/`，协议参考在 `contract/`。 见 `docs/agents/domain.md`。

### Release documentation

每次 release 后，根据该版本的源码变更检查并更新所有受影响的面向用户文档，包括 README、`docs/` 和用户可见的配置说明。文档必须反映已发布源码中的实际行为、默认值、命令和限制。

总结或编写 release 日志时只看最终净变更结果（对比上一 release 的最终代码状态），不按中间提交过程逐条罗列重构或迭代步骤。

编写 release 日志（含 QQ 群公告）保持简短、口语化、不堆砌冗长技术细节与完整检测名列表；来自 GitHub issue 的修复标注 `来自@<提交者> 的issue`，零碎小问题可一句带过。参考范例：

```text
WatchNeko 26.12.30 已发布！
下载地址：https://github.com/jiuxian1337/WatchNeko/releases/tag/26.12.30

提示：高版本支持目前仍是实验性的，如果遇到误判或其他问题，欢迎在群内或前往 GitHub Issues 反馈：
https://github.com/jiuxian1337/WatchNeko/issues

【更新内容】
1. 支持了高版本mc 但是可能还有问题我没测出来
2. 新增了一些牛逼的检测 删了一些没啥用的狗屎检测
3. 误判修复与优化
- 修复 VelocityB 重锤误判 来自@Trystage4C01 的issue
- 修复 FastBreak 高延迟误判 来自@Mr Dg23z_ 的issue
- 优化 Raycast 插值补测与统一预测引擎实体推动容差
- 然后还有一些傻逼问题
```

### Documentation scope

不要将 agent 生成的代码重构方案、架构设计、功能新增方案、实现方案、实现计划、迁移计划、任务 plan、分析记录或类似工作文档添加、暂存或提交到仓库。文件名或目录名包含 design、plan、方案、架构、迁移等词，不改变这一规则。只有面向开发者或用户、说明当前已实现且受支持的通用行为、公开接口、配置、使用方法、运维流程或协议的文档可以提交；与未实现功能、待重构功能或具体任务计划相关的文档不得提交。未实现功能的设计稿、方案稿和计划文档只能放在任务讨论或 issue 中。

### Test code

可以在本地编写、修改和运行测试。禁止将新增或修改的测试代码、测试数据、测试专用辅助工具及快照暂存或提交到仓库。提交前检查暂存区，确保提交内容不包含这些改动。

提交前必须先删除本地新增的测试代码、测试数据、测试专用辅助工具及快照（含未跟踪的 `src/test/` 文件），再暂存并提交。禁止使用 `git add -A` / `git add .`，只按具体路径暂存，并在提交前运行 `git diff --cached --stat` 确认。

### Code style

- 代码保持最精简：不写多余的判断、多余的防御性代码或意义不大的包装；不要给检查额外套 `Settings` 记录类或多余的独立 `enabled` 开关（遵循现有检查风格）。
- 结构扁平化：不要将单一检查的逻辑包装进单实例内部 `Tracker` / 状态机子类，直接展平写在检查类中。
- 调试日志开关统一：各检查自身的调试日志统一通过 `config.yml` 中对应检查节点下的 `<CheckName>.debug` 控制（由基类 `Check` 统一加载），不散落成独立 JVM 参数或各自命名的 `debug-log` 键。

### Commits

- 每次有代码或文档改动的对话结束前，在验证通过后按具体路径暂存并提交到本地分支（遵循上述 `Test code` 规则，不主动 `git push`）。
