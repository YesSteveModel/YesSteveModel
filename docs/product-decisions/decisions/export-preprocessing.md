# export-preprocessing

- Requirement: [REQ.portable-model-artifact](../requirements/req-portable-model-artifact.md#reqportable-model-artifact)
- Select: Raw 资产预处理与集成环境完整导出
- Needs:
  - 读取、转换或排除原始文件: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 已有导出物的语义: [DD.semantic-freeze-at-export](../requirements/req-preserve-model-semantics.md#ddsemantic-freeze-at-export)
  - 普通无效输入: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 保留来源创作者声明: [DD.visible-creator-attribution](selection-and-attribution.md#ddvisible-creator-attribution)
  - 导出输入的已发布范围: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog)
  - 有限工作与主循环优先: [DD.main-loop-has-priority](workload-budget.md#ddmain-loop-has-priority)

## DD.export-preprocesses-assets

- Claim: Raw 导出在形成模型制品之前完成资产预处理。
- Rationale: 错误、歧义和无关文件越晚发现，越容易在所有使用者处重复付出代价；提前校验、排除无关内容并适当压缩资产可减小制品与分发成本，也使冻结的内容成为明确的运行输入。

### BC.export-validates-declared-assets

- Claim: 导出检查资产、引用与模型定义的正确性，并消除受支持规则能唯一消除的歧义；无法唯一解释的内容不得被当作有效模型静默导出。

### BC.export-removes-unrelated-cost

- Claim: Raw 内与模型无关的文件不进入制品，不能让每次模型分享和使用都为无关内容付费。

## DD.export-runs-in-integrated-environment

- Claim: `/ysm export <model> [extra]` 与 `/ysm export-all [reg]` 仅允许服务端 level 2 管理员在当前集成服务端（integrated server）环境中执行。独立服务端（dedicated server）无论模型是否已有预览图均拒绝执行；仅凭进程中存在客户端渲染器也不能授予导出资格。Builtin 模型不可导出。
- Claim: 单项与批量导出只接受当前目录中已发布的模型，不读取未发布的来源候选。由 raw 或 legacy 转换得到的内部容器允许在缺图状态下发布并在导出时补齐图片；direct 成品缺图时禁止发布，也不能通过单项导出修复。
- Rationale: 完整导出可能需要通过真实主渲染生成预览图；统一环境资格可确保命中已有图片与冷生成具备一致、可预测的权限与终止边界。统一从已发布目录读取输入，也避免导出另起一套来源搜索与验证路径。

### BC.batch-export-freezes-published-paths

- Claim: `export-all` 只处理命令接纳时已经发布的非 builtin 模型集合，不扫描未通过验证的来源。批次启动后新增的模型留待下一批处理，尚未开始便被移除或更换内容的项直接跳过；已经开始的项不得静默切换为另一份模型内容。
- Claim: `reg` 支持按整条目录路径区分大小写的简单通配符匹配（`*` 与 `?`，不作为正则或转义解释）；省略参数时匹配全集，传入显式空串或无匹配项时视为成功但选集为空。
- Claim: 单项失败不阻止其他有效项导出；批次报告逐项结果与汇总，已成功提交的产物不因其他项失败而撤回。

### BC.export-produces-complete-independent-artifacts

- Claim: 每个成功导出的产物都是完整、可独立重载的当前版本容器文件，保留原有的模型来源身份、署名、行为以及有效的作者图及其来源声明。仅在缺少作者图时才采用适用的独立缓存图或真实生成的预览图，并标明其生成来源；不得用占位图（placeholder）冒充成功。
- Claim: 输出产物必须通过验证才能替换目标文件；导出失败时保留原始来源及原有的有效输出。导出产物始终独立于原始来源。
