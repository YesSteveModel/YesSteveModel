# export-preprocessing

- Requirement: [REQ.portable-model-artifact](../requirements/req-portable-model-artifact.md#reqportable-model-artifact)
- Select: Raw 资产预处理与集成环境完整导出
- Needs:
  - 读取、转换或排除原始文件: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 已有导出物的语义: [DD.semantic-freeze-at-export](../requirements/req-preserve-model-semantics.md#ddsemantic-freeze-at-export)
  - 普通无效输入: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 保留来源创作者声明: [DD.visible-creator-attribution](selection-and-attribution.md#ddvisible-creator-attribution)
  - 导出输入的已发布范围: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog)

## DD.export-preprocesses-assets

- Claim: Raw 导出在成包前完成资产预处理。
- Rationale: 提前校验、去噪与适当压缩可避免所有使用方重复为错误与无关文件付费，使冻结内容成为明确运行输入。

### BC.export-validates-declared-assets

- Claim: 导出校验资产、引用与模型定义，并消除受支持规则可唯一消解的歧义；无法唯一解释的内容不得静默导出。

### BC.export-removes-unrelated-cost

- Claim: Raw 中与模型无关的文件不进入制品。

## DD.export-runs-in-integrated-environment

- Claim: 导出仅在具备客户端渲染能力的集成环境中提供，独立服务端拒绝执行；仅消费当前已发布目录的非 builtin 模型，产出完整可独立重载的制品（保留原身份、署名、行为与有效作者图，仅缺图时补齐真实预览图，禁止占位图冒充），失败时不修改来源或破坏既有输出。
- Rationale: 完整导出可能需经真实渲染补图，统一限定集成环境与已发布目录输入，保证权限与结果边界一致，避免另起来源校验路径。
