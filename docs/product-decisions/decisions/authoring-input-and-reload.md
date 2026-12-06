# authoring-input-and-reload

- Requirement: [REQ.create-and-select-models](../requirements/req-create-and-select-models.md#reqcreate-and-select-models)
- Select: Blockbench 创作体系、逻辑来源链接、添加模型与显式热加载
- Needs:
  - 加载用户来源: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 热加载发布: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog)
  - 修改已支持作品: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)
  - 内容无效: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.bedrock-creator-ecosystem

- Claim: 模型采用基岩版的体素几何、Molang、动画与动画控制器创作体系。
- Rationale: 体素美术风格契合 Minecraft，基岩版已有设计经验和创作者生态，Blockbench 提供成熟建模工具；复用这些基础可降低创作、学习与维护成本。

### BC.supported-bedrock-content-is-authorable

- Claim: 创作者能够将 Blockbench 等工具制作的受支持几何体、动画、控制器和纹理组织成模型；采用基岩版体系不自动承诺支持其全部特性。

## DD.custom-content-hot-load

- Claim: 玩家添加和创作者迭代模型后，可以在游戏进程内热加载该内容。
- Rationale: 自定义模型和创作调试需要反复修改与观察，每次变化都重启游戏会显著增加日常创作和使用成本。

### BC.model-edit-can-reload-in-game

- Claim: 新增或更新的模型通过验证后，可通过显式 reload 或既有生命周期触发进入当前可用模型列表；文件变动本身不会自动触发扫描，无效内容不得破坏既有游戏状态。

### BC.catalog-links-preserve-logical-location

- Claim: 全局与实例两处模型目录同时参与发现（旧版 `custom` 与 `auth` 目录既不参与发现，也不自动迁移）。用户可使用文件系统链接（符号链接或 directory junction）挂载根目录之外的模型来源：发布地址与 pack 层级沿配置根下的逻辑位置命名并区分来源根，不以物理目标路径或内容身份替代；模型身份仍由已验证内容决定。
- Claim: 链接允许用于模型扫描根、目录分组、pack 元数据及模型入口，禁止用于 raw 模型内部的文件或子目录以控制输入捕获复杂度。使用链接不放宽内容验证、来源保护或权限边界；断链、访问失败、祖先环或非法内部链接仅拒绝受影响分支，不阻塞健康同级项。目录观察不完整时不据此删除旧项（详见[目录发布](catalog-publication.md#bccatalog-defines-current-content)），修复本地输入本身也不自动触发重载。
