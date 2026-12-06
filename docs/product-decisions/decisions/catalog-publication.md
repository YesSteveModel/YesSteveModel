# catalog-publication

- Requirement: [REQ.authoritative-model-lifecycle](../requirements/req-authoritative-model-lifecycle.md#reqauthoritative-model-lifecycle)
- Select: 目录与内容完整发布、热加载与已有使用
- Needs:
  - 判定精确内容与本地替代: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities)
  - 扫描或隔离本地来源: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 候选构造失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.single-current-catalog

- Claim: 当前目录只接纳通过来源验证的完整模型条目，确保浏览、选择和实际使用看到一致的内容；热加载期间，已有使用继续保持有效。
- Rationale: 个别坏模型或耗时扫描不必阻挡其他已验证内容投入使用，但残缺条目、混合表示与失败写入绝不能成为有效版本；扫描只有在完整观察根目录后才能确认旧项已删除，且热加载不应中断已取得并验证的现有使用。

### BC.catalog-defines-current-content

- Claim: 热加载与来源切换只发布通过验证的完整条目，有效项可在本次扫描结束前分批可用。损坏的新项不得覆盖当前有效项；扫描无法完整观察某个根目录时，不得据此删除未确认缺失的旧项。当前目录对同一模型给出一致内容，条目被省略或替换既不撤销已有合法使用，也不授予处置原始输入的权利。

普通来源按本轮最先通过来源验证并被目录接纳的 `ModelId` 占位，来源位置、全局/实例根与路径排序均不授予优先级；本轮首次接纳前旧条目继续有效，之后到达的重复项报告冲突。Builtin 只保护保留身份，不保护相对名称。HUD 与模型页面仅展示本地目录的活跃扫描进度并在结果确认后隐藏；扫描进行中的重复热加载不重置本轮进度，旧轮次的迟到结果不得覆盖新轮次。

### BC.retired-content-remains-valid

- Claim: 模型退出当前目录或其只读来源随后被替换、删除、损坏或暂时不可访问后，已取得并验证的资源仍可安全完成现有使用；未来需重新读取该来源的局部操作可以失败。一个使用者结束使用不得使其他使用者的模型资源失效。

世界实体在新目标准备期间继续保留当前健康且获准的安装，直至新安装完整发布、实体离场或收到终止处置（分类降级见 [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)）。

### BC.cache-publishes-only-verified-exact-content

- Claim: 存储只发布验证通过且属于所需表示的完整结果；中断或失败不得将半写入内容暴露为有效模型，也不得破坏已有有效版本。读取容器与资产时必须按实际消费范围验证完整性，不得以历史成功或文件头自证替代校验。

发现派生产物内容损坏时，仅撤销原生产实例的复用资格，物理文件等待活跃消费者保护允许后再清理（同身份的新生产实例不继承旧损坏反馈）；访问失败、取消与 OOM 不撤销复用资格。
