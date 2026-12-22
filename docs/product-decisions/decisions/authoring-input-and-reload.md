# authoring-input-and-reload

- Requirement: [REQ.create-and-select-models](../requirements/req-create-and-select-models.md#reqcreate-and-select-models)
- Select: Blockbench 创作体系、添加模型、来源链接与热加载
- Needs:
  - 加载用户来源: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 热加载发布: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog)
  - 修改已支持作品: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)
  - 内容无效: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.bedrock-creator-ecosystem

- Claim: 模型采用基岩版体素几何、Molang、动画与动画控制器创作体系。
- Rationale: 体素风格契合 Minecraft，复用基岩版生态与 Blockbench 可降低创作、学习与维护成本。

### BC.supported-bedrock-content-is-authorable

- Claim: 创作者可将 Blockbench 等工具制作的受支持几何、动画、控制器与纹理组织成模型；采用该体系不自动承诺支持其全部特性。

## DD.custom-content-hot-load

- Claim: 玩家添加或创作者迭代模型后，可在游戏进程内热加载内容。
- Rationale: 创作与调试需反复修改观察，每次变更重启游戏成本过高。

### BC.model-edit-can-reload-in-game

- Claim: 通过验证的新增或更新模型可经显式热加载进入当前列表与后续使用；文件变动不自动触发重载，无效内容不得破坏既有游戏状态。

### BC.catalog-links-preserve-logical-location

- Claim: 文件系统链接挂载的外部来源保持配置根下的逻辑位置，模型身份仍由已验证内容决定；链接不放宽内容验证、来源保护或权限边界，异常链接仅隔离受影响分支。
