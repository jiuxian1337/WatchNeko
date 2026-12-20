## Agent skills

### Issue tracker

Issues and specs live as GitHub issues in `jiuxian1337/WatchNeko`, driven with the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Five canonical triage roles map to same-named GitHub labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

本仓库不维护 `GLOSSARY.md` 与 `docs/adr/`：面向用户的文档在 `docs/`，协议参考在 `contract/`。 见 `docs/agents/domain.md`。

### Release documentation

每次 release 后，根据该版本的源码变更检查并更新所有受影响的面向用户文档，包括 README、`docs/` 和用户可见的配置说明。文档必须反映已发布源码中的实际行为、默认值、命令和限制。

### Test code

可以在本地编写、修改和运行测试。禁止将新增或修改的测试代码、测试数据、测试专用辅助工具及快照暂存或提交到仓库。提交前检查暂存区，确保提交内容不包含这些改动。
