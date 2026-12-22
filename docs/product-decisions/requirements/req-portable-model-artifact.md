# REQ.portable-model-artifact

- Claim: 创作者和玩家必须能用独立制品分享完整模型定义，使用方可以取得所需内容而不依赖原作者的 raw 文件目录。
- Decision-status: Complete
- Motivation: [PG.creator-controlled-content](../shared.md#pgcreator-controlled-content); [PG.shared-multiplayer-presentation](../shared.md#pgshared-multiplayer-presentation)

## DD.single-file-model-container

- Claim: 模型以单文件容器携带清单及其全部资产。
- Rationale: 单文件比松散目录更易分发且不易遗漏，清单对齐分发单元与模型定义边界。

### BC.container-carries-model-definition

- Claim: 容器自包含几何体、动画、控制器、纹理、i18n、脚本、声音及清单、配置与元数据，不依赖作者工作目录。

## DD.image-policy-balances-fidelity-and-cost

- Claim: 图片处理以整体视觉保真为先，接纳常见输入与适配平台解码，优先复用合规内容并控制受限设备成本。
- Rationale: 资产会反复分发，体积优化收益高；但小图与体素纹理的少量像素承载关键信息，保真优先于极限压缩，且不作无收益重编码。

### BC.asset-compression-keeps-content

- Claim: 不得丢弃所需内容，须保留小图与体素纹理的色彩、形状与透明边界；非纹理展示图允许有损但不显著失真。已合规图片可直接复用；受限设备可采用低成本处理，但不降保真与解码兼容。

### BC.common-image-inputs-and-decoding

- Claim: 接纳合法 PNG、JPEG 输入（不得因无损流程拒绝 JPEG）；达基线的移动环境保留 WebP、AVIF 解码，不因本机策略拒绝既有作品，且不扩大平台范围。

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| Raw 预处理与集成环境导出 | Raw 导出前完成预处理；仅集成环境提供导出，只从已发布目录的非 builtin 模型生成独立成品 | [export-preprocessing](../decisions/export-preprocessing.md) |
| 用户来源只读与缓存边界 | 用户来源与原始文件只读，模型管理仅处置自有缓存，独立预览不回写来源 | [artifact-storage](../decisions/artifact-storage.md) |

## Uses

- [DD.catalog-before-model-body — 按需验证目标依赖](../decisions/model-distribution.md#ddcatalog-before-model-body)
- [DD.single-current-catalog — 只发布完整有效内容](../decisions/catalog-publication.md#ddsingle-current-catalog)
