# artifact-storage

- Requirement: [REQ.portable-model-artifact](../requirements/req-portable-model-artifact.md#reqportable-model-artifact)
- Select: 用户来源只读、独立预览与缓存处置边界
- Needs:
  - 判断精确身份与本地例外: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities)
  - 兼容旧输入: [DD.semantic-freeze-at-export](../requirements/req-preserve-model-semantics.md#ddsemantic-freeze-at-export)
  - 失败写入: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.user-model-sources-are-readonly

- Claim: Local catalog 的用户来源目录与原始文件是只读输入；模型管理只能修改或删除自身管理的缓存。
- Rationale: 用户来源可能是作品的唯一原件，内容错误或暂时不可访问都不赋予模组处置它的权利；缓存则是可重建的派生物。区分输入与缓存，避免将局部错误升级为作品丢失。

### BC.local-catalog-input-is-never-mutated

- Claim: 无论正常加载、转换、热加载、内容损坏还是访问失败，YSM 都不得修改、覆盖或删除 local catalog 的用户来源目录、原始文件及指向它们的符号链接目标；允许创建正常缺失的根目录，但不修复断链、替换链接或代建链接目标。更新内存目录或生成独立缓存产物不改变此边界。

### BC.cache-maintenance-does-not-own-sources

- Claim: 缓存的写入、替换、清理与淘汰严格限定于 YSM 自身管理的缓存区域，绝不得延伸至用户来源。访问失败不能证明内容损坏；替换有效缓存失败时必须保留原有有效目标，清理不得删除仍在被活跃使用的内容。

### BC.generated-preview-is-an-independent-cache

- Claim: 按需或显式生成的独立预览图保存于独立缓存区域，正常浏览与运行期间不得回写或替换来源容器。可正常解码的替换图可用于展示与后续导出，但缓存中存在图片不授予模型使用权，也不放宽模型及声明图片的完整性校验。
