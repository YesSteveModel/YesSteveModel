# selection-and-attribution

- Requirement: [REQ.create-and-select-models](../requirements/req-create-and-select-models.md#reqcreate-and-select-models)
- Select: GUI 选模、偏好记忆、姿态保护、缺图观察与署名
- Needs:
  - 许可与权限: [DD.mod-and-model-licenses-are-independent](../requirements/req-understand-content-rights.md#ddmod-and-model-licenses-are-independent); [DD.selection-permission-is-separate-from-asset-access](model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 目录与姿态: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog); [DD.hierarchical-bone-animation](bone-and-controller.md#ddhierarchical-bone-animation)
  - 失败隔离: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.visual-model-selection

- Claim: 模型选择是面向普通玩家的 GUI 能力。
- Rationale: 界面交互比文件组织或命令更适合日常浏览与切模。

### BC.gui-selects-available-model

- Claim: GUI 展示当前列表并支持选择，多人以服务端为准；不开页全量加载，不将仅可浏览或已有资产误示为可选。本机记忆模型与纹理偏好，服务端指派、回退或读败不改写。

### BC.gui-demand-follows-current-intent

- Claim: 翻页与切模仅服务当前意图，不为放弃页面持续发起昂贵工作，离开及时释放展示用途；选择立即反馈，失败不回滚权威状态。

### BC.gui-framing-preserves-author-pose

- Claim: GUI 与预览保留作者姿态，不修复几何、动画或适配（[默认动画边界](bone-and-controller.md#bcanimation-reuse-does-not-guarantee-artistic-fit)不变）；异常数据不污染他卡或后续帧。

### BC.gui-preview-absence-is-session-observed

- Claim: 预览区分有效图、合法缺图与加载失败：合法缺图不影响使用且普通浏览不补图，观察仅限当次会话对应内容；无图无 3D 时显占位图并按权限给出非授权指引，单次失败不永久标坏模型。

## DD.visible-creator-attribution

- Claim: 来源创作者信息随模型展示，并在模组控制环节保持完整。
- Rationale: 复用输入元数据可保留归属，无需承担权属认证或外部防篡改责任。

### BC.attribution-travels-with-model

- Claim: 导入、转换、加载、导出、分享和 GUI 展示须保留输入署名，不得改写、替换、丢弃或因内部表示变化丢失。

### BC.attribution-protection-has-an-input-boundary

- Claim: 署名保护以输入声明为界，不认证权属也不防外部篡改；输入缺失或被改不承诺恢复，不得猜测或改署制作组名义。
