# selection-and-attribution

- Requirement: [REQ.create-and-select-models](../requirements/req-create-and-select-models.md#reqcreate-and-select-models)
- Select: GUI 模型选择、本地偏好记忆、作者姿态保护、缺图指引与创作者署名
- Needs:
  - 许可与权限: [DD.mod-and-model-licenses-are-independent](../requirements/req-understand-content-rights.md#ddmod-and-model-licenses-are-independent); [DD.selection-permission-is-separate-from-asset-access](model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 目录与姿态: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog); [DD.hierarchical-bone-animation](bone-and-controller.md#ddhierarchical-bone-animation)
  - 失败隔离: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.visual-model-selection

- Claim: 模型选择是面向普通玩家的 GUI 能力。
- Rationale: 玩家需直观浏览并切换外观；相比理解文件组织或命令语法，界面交互更贴合日常使用。

### BC.gui-selects-available-model

- Claim: GUI 展示当前模型列表并支持选择；多人可用性与结果以服务端裁决为准，不得因打开列表全量加载，也不得将仅可浏览或已取得资产的模型误示为有权选择。普通列表不增加来源根导航层，各来源根顶层条目并排展示。
- Claim: 本地模式按玩家与[目录恢复规则](model-identity.md#bcmodel-id-routes-domain-identity)记忆选择（显式选择 intrinsic 独立保存），跨身份恢复尽量保留原纹理、缺失则用默认纹理；目录暂缺时保留意图并暂用回退。单机与联机共用按玩家与完整 `ModelId` 记住的纹理偏好；联机状态、服务端指派、临时回退或读取失败均不改写本地记录。

### BC.gui-demand-follows-current-intent

- Claim: 快速翻页或切模不为已放弃意图持续发起昂贵工作，退出或切换及时释放展示用途。选择应立即反馈，超时或失败不回滚权威状态；进入纹理详情须基于当前已就绪的合法目标。

### BC.gui-framing-preserves-author-pose

- Claim: GUI 展示与预览图生成不改写作者骨骼姿态，也不替作者修复几何、动画或艺术适配（[默认动画适配边界](bone-and-controller.md#bcanimation-reuse-does-not-guarantee-artistic-fit)不变）。空几何或非法数值不得污染后续正常帧或其他卡片。

### BC.gui-preview-absence-is-session-observed

- Claim: 预览图区分有效图片、合法缺图（独立图缺失或损坏）与实际失败（声明的内嵌图无效）。合法缺图不影响使用，普通浏览不触发管理补图或上传；缺图结论仅限当前会话对应内容，不跨会话或跨内容沿用。无图且无 3D 时显示占位图，按当前权限展示指引（level 2 管理员看到补图与导出 `.mxc` 指引，普通玩家看到联系管理员提示，提示不授权）；实际失败结束等待，不显示缺图指引，也不永久标坏模型。

## DD.visible-creator-attribution

- Claim: 来源创作者信息随模型展示，并在模组控制的处理与呈现环节保持完整不被篡改。
- Rationale: 分享与选择不能切断作品与创作者的关联；复用输入元数据即可保护署名，无需制作组承担身份认证或外部防篡改责任。

### BC.attribution-travels-with-model

- Claim: 模组控制的导入、转换、加载、导出、分享和 GUI 展示须保留输入中已有的创作者署名，不得改写、替换、丢弃或因内部表示变化而丢失。

### BC.attribution-protection-has-an-input-boundary

- Claim: 署名保护以输入声明为边界，不认证权属也不阻止外部篡改；输入缺失或外部被改时不承诺恢复，不得猜测作者或改署制作组名义补齐。
