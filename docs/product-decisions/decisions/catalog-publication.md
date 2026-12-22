# catalog-publication

- Requirement: [REQ.authoritative-model-lifecycle](../requirements/req-authoritative-model-lifecycle.md#reqauthoritative-model-lifecycle)
- Select: 目录与内容完整发布、热加载与已有使用
- Needs:
  - 判定精确内容与本地替代: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities)
  - 扫描或隔离本地来源: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 候选构造失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.single-current-catalog

- Claim: 当前目录只接纳通过验证的完整条目，保证浏览、选择与使用一致；热加载期间已有使用保持有效。
- Rationale: 坏模型或长扫描不阻挡其他有效内容，但残缺条目、混合表示与失败写入绝不能发布；未完整观察根目录前不得确认删除，且热加载不中断既有使用。

### BC.catalog-defines-current-content

- Claim: 仅发布通过验证的完整条目（可分批可用）；损坏新项不覆盖旧项，未完整观察根目录时不删旧项；单轮 `ModelId` 冲突由先被接纳者占位（来源位置无优先级），旧轮次结果不覆盖新轮次。目录变更不撤销已有使用，也不授予处置原件的权利。

### BC.retired-content-remains-valid

- Claim: 模型退出目录或来源变更、损坏、不可访问后，已验证资源仍可安全完成现有使用（单方结束不影响他方）；切模准备期间保持当前健康表现，直至新内容就绪或进入[分类降级](model-fallback.md#dddefault-model-is-reliability-baseline)。

### BC.cache-publishes-only-verified-exact-content

- Claim: 存储只发布验证通过且匹配所需表示的完整结果，失败或中断不得暴露半写入内容或破坏旧版本；读取按消费范围校验完整性。
