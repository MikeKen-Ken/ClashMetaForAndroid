# 议题追踪器：本地 Markdown

本仓库的议题（issue）和规格说明（spec）作为 Markdown 文件存放在 `.scratch/` 中。

## 约定

- 每个功能对应一个目录：`.scratch/<feature-slug>/`
- 规格说明文件为 `.scratch/<feature-slug>/spec.md`
- 实现议题为每个工单一个文件，位于 `.scratch/<feature-slug>/issues/<NN>-<slug>.md`，从 `01` 开始编号，绝不使用合并的单一工单文件
- 分拣状态记录在每个议题文件顶部附近的 `Status:` 行中（角色字符串参见 `triage-labels.md`）
- 评论与对话历史追加在文件底部的 `## Comments` 标题下

## 当技能要求“发布到议题追踪器（publish to the issue tracker）”时

在 `.scratch/<feature-slug>/` 下创建一个新文件（如有需要则先创建目录）。

## 当技能要求“获取相关工单（fetch the relevant ticket）”时

读取所引用路径下的文件。用户通常会直接传入路径或议题编号。

## 寻路（Wayfinding）操作

由 `/matt-in-wayfinder` 使用。**地图（map）**是一个文件，每个工单对应一个**子（child）**文件。

- **地图（Map）**：`.scratch/<effort>/map.md`（承载 Notes / Decisions-so-far / Fog 正文）。
- **子工单（Child ticket）**：`.scratch/<effort>/issues/NN-<slug>.md`，从 `01` 开始编号，正文中包含问题。`Type:` 行记录工单类型（`research`/`prototype`/`grilling`/`task`）；`Status:` 行记录 `claimed`/`resolved`。
- **阻塞关系（Blocking）**：顶部附近的 `Blocked by: NN, NN` 行。当其中列出的所有文件都处于 `resolved` 状态时，该工单即解除阻塞。
- **前沿（Frontier）**：扫描 `.scratch/<effort>/issues/` 中未关闭、未被阻塞且未被认领的文件；按编号排在最前的胜出。
- **认领（Claim）**：在开始任何工作前设置 `Status: claimed` 并保存。
- **解决（Resolve）**：在 `## Answer` 标题下追加答案，设置 `Status: resolved`，然后在 `map.md` 中将一条上下文指针（摘要 + 链接）追加到地图的 Decisions-so-far 中。
