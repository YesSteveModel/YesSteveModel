# REQ.portable-model-artifact

- Claim: 创作者和玩家必须能用独立制品分享完整模型定义，使用方可以取得所需内容而不依赖原作者的 raw 文件目录。
- Decision-status: Complete
- Motivation: [PG.creator-controlled-content](../shared.md#pgcreator-controlled-content); [PG.shared-multiplayer-presentation](../shared.md#pgshared-multiplayer-presentation)

## DD.single-file-model-container

- Claim: 模型以一个容器文件携带清单及其组织的资产。
- Rationale: 玩家分发单个文件比维护一组有相对引用的松散文件更直接，也更不容易漏掉模型所需内容；清单把分发单元与模型定义的边界对齐。

### BC.container-carries-model-definition

- Claim: 容器保存几何体、适配的动画、控制器、纹理、i18n 字符串、脚本、声音，以及清单引用、配置和元数据，不要求接收者同时取得作者的工作目录。

## DD.image-policy-balances-fidelity-and-cost

- Claim: 模型图片压缩与媒体处理以保持整体视觉效果为先，接纳常见图片输入并维持适配平台解码能力，优先复用合规内容并控制受限设备的处理成本。
- Rationale: 同一资产会向多位玩家反复分发，体积优化收益显著；但小图与体素模型纹理中少量像素承载关键艺术信息，失真会直接破坏作品，因此整体视觉保真优先于极限压缩率，且不要求为统一表示做无收益的重复处理。

### BC.asset-compression-keeps-content

- Claim: 压缩和媒体处理不得丢弃模型所需内容，必须保持整体视觉效果，尤其应保留小图和体素模型纹理中的色彩、形状与透明边界（不要求恢复输入中已丢失的信息）。GUI 前景/背景、预览图、图标、头像等非纹理展示图允许在保持整体视觉效果的前提下使用有损表示，但不得导致小图显著失真。

### BC.common-image-inputs-and-decoding

- Claim: 合法的 PNG、JPEG 图片均可作为模型图片资产进入处理流程，不得仅因后续采用无损处理就拒绝 JPEG 输入。满足本目录树平台基线与 Android 启动器前提的移动环境保留 WebP 与 AVIF 解码能力，不因本机编码策略不同拒绝既有作品；格式兼容不扩大平台范围。

### BC.media-processing-avoids-unnecessary-work

- Claim: 已满足质量与使用要求的合法图片可以直接复用，不要求为统一表示重复处理；受限设备可采用较低成本的处理方式，但不降低既有作品的解码兼容与整体视觉保真要求。

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| Raw 资产预处理、集成环境单项与固定集合完整导出 | Raw 导出在成包前完成资产预处理；`/ysm export` 与 `export-all` 仅限 level 2 管理员在集成服务端执行，builtin 不可导出 | [export-preprocessing](../decisions/export-preprocessing.md) |
| 用户来源只读、独立预览与缓存处置边界 | Local catalog 的用户来源目录与原始文件为只读输入，模型管理只修改或删除自有缓存，独立预览不回写来源 | [artifact-storage](../decisions/artifact-storage.md) |

## Uses

- [DD.catalog-before-model-body — 按需取得经过验证的目标依赖](../decisions/model-distribution.md#ddcatalog-before-model-body)
- [DD.single-current-catalog — 只发布完整有效内容](../decisions/catalog-publication.md#ddsingle-current-catalog)
