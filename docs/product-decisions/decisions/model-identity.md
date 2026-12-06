# model-identity

- Requirement: [REQ.authoritative-model-lifecycle](../requirements/req-authoritative-model-lifecycle.md#reqauthoritative-model-lifecycle)
- Select: 来源与业务身份、同源复用与精确内容
- Needs:
  - 处理模型制品: [DD.single-file-model-container](../requirements/req-portable-model-artifact.md#ddsingle-file-model-container)
  - 按需验证表示: [DD.catalog-before-model-body](model-distribution.md#ddcatalog-before-model-body)

## DD.model-and-representation-identities

- Claim: `ModelId` 是完整的规范（canonical）文本身份，形式为 `hash:` 来源摘要、`owner/name` 或 `owner/name@SemVer`。命名身份本身不证明相同内容或同一作者。业务身份与精确容器表示属于不同的等价关系。
- Rationale: 选择、授权与跨领域引用需要稳定标识模型来源，而远端内容获取则必须证明拿到的是精确内容；已验证的本地同源替代与逐块复用可节省重复传输，同时保持各模型各自的元数据与权限边界。

### BC.model-id-routes-domain-identity

- Claim: `ModelId` 是选择、授权与跨领域引用的完整业务身份。普通默认源使用自身的 `ModelId`，intrinsic default 保持独立的发布角色；视觉相同不会导致身份合并。

选择恢复优先匹配仍在当前目录中的原 `ModelId`（即使其目录位置已移动）；原身份缺失后，可按接纳时保存的完整目录地址（保留来源根、大小写与后缀）查找替代项。跨身份恢复视为一次新选择，采用替代项自身的资格、纹理与模型状态。

### BC.remote-content-requires-exact-representation

- Claim: 客户端按所请求模型的精确容器身份取得并验证元数据。当前会话允许该模型的相应用途时，同一远端缓存区域内可复用其他模型已取得且符合本次描述符的内容块；资产引用、展示或运行权限及联网补取仍以本次请求的模型为准。

### BC.verified-local-representation-may-substitute

- Claim: 只有通过完整验证且 `hash:` `ModelId` 相同的本地模型可满足同源需求，此时无需与远端容器字节相同；命名身份则始终要求精确匹配容器身份。本地内容与远端要求的真实身份不得互相冒充，各自的来源归属、派生产物归属及服务端发布权限保持独立。
