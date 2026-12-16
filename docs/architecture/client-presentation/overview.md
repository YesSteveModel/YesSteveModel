# 客户端展示设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

客户端展示层消费目录数据，呈现模型卡片图片、实时 3D 预览与扫描进度，并提交资源需求与用户选择。Metadata 可读、图片可用与 3D 安装各自推进；页面管当前交互、展示资格、图片适配与子页导航，主动选择归[选择与 Roaming](../model-management/selection/overview.md)，资源准备归[需求协调](../model-management/demand/overview.md)。依据：[创作与选择](../../product-decisions/requirements/req-create-and-select-models.md#reqcreate-and-select-models)、[模型授权](../../product-decisions/decisions/model-authorization.md)。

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

模型主界面与子页锚定创建时世界生命周期（弱引用世界与页面）：无有效世界拒开，`LevelEvent.Unload`（早于换 `level`）立即终止且不再接纳旧世界新流程；页面移除关卡片、图片 batch 与私有预览实体并显式清 widgets/focus/narration，预览 `FakePlayer` 不跨世界迁移。模型页与纹理页各经 `PageScope` 绑当前连接：翻页或列表成员/顺序/内容变化换 scope（先建新再关旧），内容未变 resize/init 留停留起点；纹理页同模型表示与访问资格下跨分页留已生成缩略图。

#### 生命周期与失败

单卡失展示资格结束本卡安装、私有态与展示引用，页面留已接纳目标准备。关页若在活跃读窗口先局部封口，已派发 worker 维持当帧借用，全汇合后一次解绑实体并归还图片与 `lease`。见[页面取消边界](../model-management/demand/overview.md#需求取消与失败归属)。依赖[需求协调](../model-management/demand/overview.md#seam-contract)、[实体执行](../animation/entity-lifecycle.md#seam-contract)与[模型会话](../model-management/sessions/overview.md#seam-contract)。

### 页面需求与展示消费

**前置条件与输入**

客户端 tick 推底层获取；模型列表每次 render 定帧计划，先推展示策略并领 Ready 独立 `lease`（未获名额留 Ready anchor），再绑卡、CPU 备图与求值后绘制。自动展示最多准备 GUI 离线资源；交互触发须同满连续交互资格与页面本地名额（联网另经联网准入）。

**结果与保证**

卡片加载反馈直读需求负责方状态，同观图片与当前展示资格下实时准备：合法缺图不中断实时准备，仅遇真实失败、离线 miss 或资格退出结束等待。HUD 与模型页右下角每帧各读一次 `ClientModelService.catalogProgress()`（直出[Catalog 扫描进度](../model-management/catalog/overview.md#扫描进度投影)），无扫描不绘。

目录卡、自动补图和纹理卡均以实体原点水平居中，保留[作者姿态](../../product-decisions/decisions/selection-and-attribution.md#bcgui-framing-preserves-author-pose)。只有实时目录卡读取清单的 `disable_preview_rotation`，开启时使用正视角，默认使用斜视角。实时目录卡播放 preview、hover 和 focus 动画。自动补图采用 idle、固定斜视角和透明背景。纹理卡沿用旧版固定斜视角，每张都在新动画会话的首帧截图，避免先前候选的播放进度影响后续截图。

**所有权与时序**

#### 页面与资源 owner

- **图片驻留与释放**：`PageImages` 绑当前连接管 slot、需求与独立 use；`ResidentImages` 仅按 `CustomTextureManager.Registration` 精确注册项关联驻留内容与消费者计数（不持页面/会话/RGBA/计时器，模型 adopted texture 不入此表）。建新 use 前复核成员、连接与展示资格并优先查驻留；末 use 结束交 `CustomTextureManager` 按保留期处理，物理释放或 `CustomTexture` reload/close 仅撤原精确 entry。同 `ImageIdentity` 仅签一次 CPU 准备能力，`CustomTexture` 首次 load 后无论成败即归还。Eager 模式不建不消费预览图（跳过不算缺图/失败）；信息页无预加载例外。
- **帧任务与预览池边界**：`CatalogPageFrame` 冻结 `GuiFrameInput`，循环游标每帧至多授“线程池容量 + 1”卡新准备名额（已安装动画不受限）；同图选唯一准备方合并冷前景/背景与绑定，`GuiFrameTasks` 按[模型列表的批量交接](../client-frame.md#执行权如何归还)调度和发布，异常时仍完整收尾。`ClientPreviewGenerator` 按操作数与每 tick 上限派发，`PreviewPixels.Owner` 管 backing 回收与串行 reload 门禁（关时先拒新借用，待活动借用还后释放）。目录卡、纹理候选卡与补图 `FakePlayer` 走轻量解释，中央预览走 FULL + AOT。
- **纹理缩略图与展示缓存**：`TexturePreviewBatch` 仅当前分页可取至多 4 个具名 GUI target，单 `FakePlayer` 每帧至多截 1 张，提交后复颜色纹理并恢复宿主 framebuffer/viewport/scissor，缩略图由页面直持（离页/断连/目录或资格变待当帧用完释放）。`AnimatableCacheUtil` 与 `EntityLoadEvent` 等待表独立于单次安装，按访问过期或世界卸载清理，不拥有模型卡私有预览实体。

**失败与拒收**

图片批次与缓存提交非同事务：单张失败存对应 slot 不回滚已提交项；旧页面迟到结果由原 adapter 收尾，不借新会话或复活已关页面。远端预览合法缺图观察归[模型会话](../model-management/sessions/overview.md)，GUI 只读不自建也不主动清；成员移除、表示变更、图片可读通知或会话退出撤旧记录，请求前复核原 token。已有图或匹配 3D 优先于缺图占位。[缺图契约](../../product-decisions/decisions/selection-and-attribution.md#bcgui-preview-absence-is-session-observed)

### 选择与导航交接

**边界与权威**

#### 选择与资源需求

目录仅为普通条目建卡（含 `builtin:default`）。GUI 3D 只展匹配当前请求与角色的安装，等待期显图片或占位。联机主动选择由[选择负责方](../model-management/selection/overview.md#seam-contract)同写窗口提交并发送。GUI 消费绑定对象维护的[请求关系](../animation/entity-lifecycle.md#指派请求与安装关系)，依赖不变复用，任一变化下次切换。

**前置条件与输入**

两纹理页入口均复核有效世界、切模开关、目标授权、当前选择/权威安装等待状态及所选纹理 FULL Ready，且中央实体须当场非阻塞接管独立 FULL `lease`（先借后切）；任一失败、忙碌、构造错或导航取消即释领取并拒本次导航，后续就绪需重点击。

**结果与保证**

左侧玩家名消费真实玩家选择等待态（超时仅停显示），纹理卡名直读目录译名；中央预览消费匹配 FULL Ready，候选贴图独立备 GUI 资源。

卡片快捷操作（`CatalogCardActions`）优先消费点击，不附带选择、开纹理页或资源准备：
- **Ctrl+右键**：复制卡片完整公开模型地址（无需选择权限或内容就绪）。
- **Ctrl+左键**：仅在 integrated 环境且卡片具已验证本地来源证明时，打开 raw 逻辑入口目录或文件入口逻辑父目录（builtin/远端发布/缺来源证明不授本机打开权）；宿主打开失败按能力失败反馈，不写模型失败记忆。

卡片错误提示仅展分类摘要，不因 Shift 暴露宿主路径或异常栈。

**所有权与时序**

关页归还本页用途，真实玩家选择与实体需求按各自作用域推进，见[需求协调](../model-management/demand/overview.md)。

#### 轮盘重置

[重置请求](../animation/molang-declarations.md#调用归属)不改变开页条件。主轮盘与子页共用打开时的玩家、操作和表达式代号。每次完整安装准备都会分配新代号，兼容换纹理保留原代号。GUI 在世界任务汇合后读取该安装的请求，已开页也能显示后到的提示。

按钮独立于滚动表单，优先于前一帧悬停的扇区消费点击。键鼠共用[确认入口](../model-management/selection/overview.md#轮盘确认)。受理后退出页面，原页不能再提交表单或播放，重选继续由选择负责方推进。拒绝时保留原安装的请求。

## 设计取舍

- **展示资格与资源准入分离**：防底层 Ready 回调复活已退出卡片，代价是页面显式维护卡片资格与交接。
- **语义 scope 复用**：resize 或内容未变复用 scope、实体与图片，避免无谓重建。

## 实现与验证入口

| 关注点 | 核心代码入口 |
|---|---|
| 页面与进度 | `ModelScreen`、`PlayerModelScreen`、`LoadingStateScreen`、`CatalogProgressText` |
| 卡片与帧调度 | `CatalogPageFrame`、`GuiFrameTasks`、`CatalogModelCardState`、`CatalogCardImages` |
| 图片与纹理 | `PageImages`、`ResidentImages`、`ClientAssetRepository`、`CustomTextureManager` |
| 预览与缩略图 | `ClientPreviewGenerator`、`PreviewPixels`、`PreviewRenderHost`、`TexturePreviewBatch` |
| 快捷与缓存 | `CatalogCardActions`、`CatalogModelButton`、`AnimatableCacheUtil` |
| 关联与验证 | [实体生命周期](../animation/entity-lifecycle.md)、[渲染状态](../../status/known-issues/rendering.md#gui-取景)、[模型状态](../../status/known-issues/model-management.md) |
