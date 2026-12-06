# artifact-storage

- Requirement: [REQ.portable-model-artifact](../requirements/req-portable-model-artifact.md#reqportable-model-artifact)
- Select: 用户来源只读、独立预览、显式补图持久提交与缓存处置边界
- Needs:
  - 判断精确身份与本地例外: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities)
  - 兼容旧输入: [DD.semantic-freeze-at-export](../requirements/req-preserve-model-semantics.md#ddsemantic-freeze-at-export)
  - 失败写入: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.user-model-sources-are-readonly

- Claim: Local catalog 的用户来源目录与原始文件是只读输入；模型管理只能修改或删除自身管理的缓存。
- Rationale: 用户来源可能是作品的唯一原件，内容错误或暂时不可访问都不赋予模组处置它的权利；缓存则是可重建的派生物。区分输入与缓存，使加载、转换和失败处理不会把局部错误升级为作品丢失；访问失败也不能证明缓存已经损坏。

### BC.local-catalog-input-is-never-mutated

- Claim: 无论处于正常加载、转换、热加载，还是遇到内容损坏或访问失败，YSM 都不得修改、覆盖或删除 local catalog 的用户来源目录与原始文件。指向用户来源的符号链接入口及其目标受同等保护；允许创建正常缺失的根目录，但不授予修复断链、替换链接或创建链接目标的权利。更新内存目录或生成独立缓存产物不改变这一保护边界。

### BC.cache-maintenance-does-not-own-sources

- Claim: 缓存的写入、替换、清理与淘汰严格限定于 YSM 自身管理的缓存区域，绝不得延伸至用户来源。访问失败不能证明内容损坏；替换有效缓存失败时，必须保留原有的有效目标。每次持久化工作在接纳时即固定内容来源与缓存区域，后续来源切换不重定向已接纳的工作。

全局目录已启用时，全局来源与纯远端产物归入全局缓存，实例来源与 builtin 产物归入实例缓存；全局目录停用时，全部产物归入实例缓存，且运行中途不得切换已固定的缓存根目录。缓存清理必须服从活跃消费者保护，不得删除仍在使用的内容，且拒绝已观察到的越界路径与缓存内部链接。具体索引、存储布局、锁协调与周期性清理机制由下游架构文档定义。

### BC.generated-preview-is-an-independent-cache

- Claim: 普通浏览按模型声明选择图源。已声明内嵌图时，客户端只将有效图片用于展示，不因浏览写入独立预览缓存或预热远端块缓存；未声明内嵌图时，客户端才按容器身份读取或保存收到的有效独立图。
- Claim: 按需或显式管理生成的独立预览图保存于对应内容的独立缓存区域，正常浏览与运行期间不得回写或替换来源容器。可正常解码的替换图可用于展示与后续导出，但缓存中存在图片不授予模型使用权，也不放宽模型及声明图片的完整性校验。管理补图须在当前权限下完成持久提交才算成功，仅内存可用不算成功；一旦持久提交完成，后续反馈或通知失败不改写该持久结果。
