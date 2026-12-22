# 客户端展示设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

客户端展示层消费目录呈现模型卡片图片、实时 3D 预览与扫描进度，并提交需求与用户选择。Metadata、图片与 3D 安装各自推进；页面管交互、展示资格、图片适配与导航，主动选择归[选择与 Roaming](../model-management/selection/overview.md)，资源准备归[需求协调](../model-management/demand/overview.md)。

## Seam Contract

- 卡片、图片、3D、进度与缺图反馈：[页面消费](#页面需求与展示消费)。
- 选择提交、快捷操作与纹理页导航：[选择与导航](#选择与导航交接)。

### 共同规则

适用范围：本页两项契约。

```mermaid
flowchart LR
    Catalog["目录视图"] --> Page["页面 scope 与当前输入"]
    Config["配置与连续交互"] --> Eligibility["展示资格"]
    Page --> Demand["需求协调：容量上限"]
    Demand --> Images["图片 adapter：独立结果 slot"]
    Demand --> Ready["模型准备：独立接收 lease"]
    Ready --> Install["实体完整安装"]
    Eligibility --> View["图片 / Matching 3D / 占位"]
    Images --> View
    Install --> View
    Page --> Selection["选择与 Roaming"]
    Selection --> Local["本地提交与实体指派"]
    Selection --> Send["联机发送一次"]
```

页面锚定创建时世界（弱引用世界与页面）：无有效世界拒开，`LevelEvent.Unload` 早于换 `level` 立即终止旧流程，预览 `FakePlayer` 不跨世界。模型/纹理页经 `PageScope` 绑当前连接：翻页或成员/顺序/内容变先建新再关旧，内容未变 resize/init 复用；纹理页同表示与资格跨分页留缩略图。

#### 生命周期与失败

单卡失资格仅结束本卡安装与展示引用。活跃读窗口关页先局部封口，已派发 worker 维持当帧借用，全汇合后一次解绑并还图片与 `lease`（[关页边界](../model-management/demand/overview.md#需求取消与失败归属)）。

### 页面需求与展示消费

**前置条件与输入**

tick 推底层获取；列表 render 先推策略领 Ready 独立 `lease`（未获名额留 anchor），再绑卡、备图与求值绘制。自动展示至多备离线 GUI 资源；交互触发须满连续交互资格与页面名额。

**结果与保证**

加载反馈直读需求负责方（合法缺图不中断实时准备）；HUD 与模型页每帧读 `catalogProgress()` 展[扫描进度](../model-management/catalog/overview.md#扫描进度投影)。目录卡/自动补图/纹理卡按实体原点居中保作者姿态：仅实时目录卡读 `disable_preview_rotation` 并播 preview/hover/focus；自动补图与纹理卡固定斜视角，纹理卡在新动画会话首帧截图防残留。

**所有权与时序**

#### 页面与资源 owner

- **图片驻留与释放**：`PageImages` 按连接管 slot/需求/独立 use；`ResidentImages` 仅按 `CustomTextureManager.Registration` 精确项记驻留与计数（不持页面/会话/RGBA/计时器，adopted texture 不入表）。末 use 交 `CustomTextureManager` 按保留期处理，物理释放或 reload/close 仅撤原精确 entry；同 `ImageIdentity` 仅签一次 CPU 准备，`CustomTexture` 首次 load 后无论成败归还；Eager 不消费预览图，信息页无预加载例外。
- **帧任务与预览池隔离**：`CatalogPageFrame` 冻结 `GuiFrameInput`，循环游标每帧限新准备名额（已安装动画不受限），同图唯一准备方合并冷加载；`GuiFrameTasks` 按[批量交接](../client-frame.md#执行权如何归还)调度并保异常收尾。`ClientPreviewGenerator` 按限派发，`PreviewPixels.Owner` 管 backing 回收与串行 reload 门禁（关时先拒新借用，活动借用全还释放）。目录卡/纹理卡/补图 `FakePlayer` 走轻量解释，中央预览走 FULL + AOT。
- **纹理缩略图与展示缓存隔离**：`TexturePreviewBatch` 限当前分页具名 GUI target，单 `FakePlayer` 每帧至多截 1 张并恢复 GL 状态，缩略图由页面直持；`AnimatableCacheUtil` 与 `EntityLoadEvent` 等待表独立于单次安装（过期或卸载清理），不拥有模型卡私有预览实体。

**失败与拒收**

图片批次与缓存非同事务，旧页迟到结果自清不复活已关页。远端缺图观察归[模型会话](../model-management/sessions/overview.md)，GUI 只读不自建不清。有效图或匹配 3D 优先于占位；无图且无 3D 时显占位图并按权限分角色给缺图指引（level 2 管理员见补图与导出 `.mxc` 指引，普通玩家见联系管理员提示；真实失败不显缺图指引也不标坏模型）。

### 选择与导航交接

**边界与权威**

#### 选择与资源需求

目录仅为普通条目建卡（含 `builtin:default`）；普通列表不增来源根导航层，各来源根顶层并排展示。GUI 3D 只展匹配请求与角色的安装，等待期显图片或占位。联机主动选择由[选择负责方](../model-management/selection/overview.md#seam-contract)同写窗口提交并发送；消费绑定对象请求关系，依赖不变复用。

**前置条件与输入**

两纹理页入口核有效世界、切模开关、授权、等待态与所选纹理 FULL Ready，中央实体非阻塞先借独立 FULL `lease` 后切；任一失败/忙碌/取消即释领取并拒导航。

**结果与保证**

卡片快捷操作（`CatalogCardActions`）优先消费点击，不附带选择、开纹理页或准备：
- **Ctrl+右键**：复制完整公开模型地址（无需权限或就绪）。
- **Ctrl+左键**：仅 integrated 且具已验证本地来源证明时，打开 raw 逻辑入口目录或文件入口逻辑父目录（builtin/远端/缺证明不授本机打开权）；打开失败仅按能力失败反馈，不写模型失败记忆。

错误提示仅展分类摘要，不因 Shift 暴露宿主路径或异常栈。

**所有权与时序**

关页归还本页用途，真实玩家选择与实体需求独立推进。

#### 轮盘重置

[重置请求](../animation/molang-declarations.md#调用归属)不改开页条件。主轮盘与子页共用打开时的玩家、操作与表达式代号（完整安装换代，兼容换纹理留原代号）；世界任务汇合后读安装请求。重置按钮优先于悬停扇区，键鼠共用[确认入口](../model-management/selection/overview.md#轮盘确认)；受理后退页禁重复提交，拒绝留原请求。

## 设计取舍

- **展示资格与资源准入分离**：防 Ready 回调复活已退出卡片，代价是页面显式维护资格与交接。
- **语义 scope 复用**：resize 或内容未变复用 scope、实体与图片，避免无谓重建。

## 实现与验证入口

| 关注点 | 核心代码入口 |
|---|---|
| 页面与进度 | `ModelScreen`、`PlayerModelScreen`、`LoadingStateScreen`、`CatalogProgressText` |
| 卡片与帧调度 | `CatalogPageFrame`、`GuiFrameTasks`、`CatalogModelCardState`、`CatalogCardImages` |
| 图片与纹理 | `PageImages`、`ResidentImages`、`ClientAssetRepository`、`CustomTextureManager` |
| 预览与缩略图 | `ClientPreviewGenerator`、`PreviewPixels`、`PreviewRenderHost`、`TexturePreviewBatch` |
| 快捷与缓存 | `CatalogCardActions`、`CatalogModelButton`、`AnimatableCacheUtil` |
| 关联与验证 | [实体生命周期](../animation/entity-lifecycle.md)、[渲染](../../status/known-issues/rendering.md#gui-取景)、[模型](../../status/known-issues/model-management.md) |
