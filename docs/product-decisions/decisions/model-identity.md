# model-identity

- Requirement: [REQ.authoritative-model-lifecycle](../requirements/req-authoritative-model-lifecycle.md#reqauthoritative-model-lifecycle)
- Select: 来源与业务身份、同源复用与精确内容
- Needs:
  - 处理模型制品: [DD.single-file-model-container](../requirements/req-portable-model-artifact.md#ddsingle-file-model-container)
  - 按需验证表示: [DD.catalog-before-model-body](model-distribution.md#ddcatalog-before-model-body)

## DD.model-and-representation-identities

- Claim: `ModelId`（`hash:`、`owner/name`、`owner/name@SemVer`）承担来源与业务身份；命名身份不证明同内容或同作者，业务身份与精确容器表示是不同等价关系。
- Rationale: 业务引用需稳定标识来源，远端获取须验证精确内容；本地同源替代与内容块复用可省带宽，但不得混用资产与权限边界。

### BC.model-id-routes-domain-identity

- Claim: `ModelId` 路由选择、授权与跨领域引用（内置默认独立，视觉相同不合并）；选择恢复优先匹配原 `ModelId`，缺失时可按原目录位置寻替代项并视为新选择。

### BC.remote-content-requires-exact-representation

- Claim: 远端取得或复用的内容须精确匹配所请求模型及其容器表示；允许复用已验证的相同内容块，但不得拼合不同容器资产，引用与权限仍归本次模型。

### BC.verified-local-representation-may-substitute

- Claim: 仅完整验证且 `hash:` `ModelId` 相同的本地模型可替代远端同源表示（无需字节相同）；命名身份须精确匹配容器。本地与远端身份不得互冒，来源与权限独立。
