# 动画设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

动画子系统运行在客户端，将只读模型资源、游戏观察值、服务端状态投影与本地输入求值为骨骼姿态及受控效果；服务端不计算逐骨骼动画。产品语义见[实体动画求值](../../product-decisions/requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)。

```mermaid
flowchart LR
    Model["共享动画、Controller 与程序"] --> Eval["单实体私有求值"]
    Input["游戏、服务端与本地输入"] --> Eval
    Eval --> Pose["BoneAttribute"]
    Eval --> Effects["获准效果"]
    Pose --> Extract["Native Extract"]
```

| 下级子系统 | 独立交接职责 |
|---|---|
| [实体模型使用](entity-lifecycle.md#seam-contract) | 指派、完整安装、执行权交接与使用结束 |
| [Controller、播放与声音触发](controllers-and-playback.md#seam-contract) | 动作选择、离散推进与声音触发 |
| [Molang 运行](molang-runtime.md#seam-contract) | 准备产物、实体求值轮、效果与短期程序接纳 |

[共同声明](molang-declarations.md)、[静态语言](molang-static-language.md)与[解释语义](molang-interpreter.md)分别约束扩展接入、AOT 与 GUI 动态表达式，不建独立运行作用域。

## Seam Contract

| 消费者问题 | 具体契约 |
|---|---|
| Ready 候选如何成为当前模型使用，何时结束？ | [模型使用与完整安装](entity-lifecycle.md#模型使用与完整安装) |
| worker 或 GUI 任务何时归还更新态？ | [执行权与任务交接](entity-lifecycle.md#执行权与任务交接) |
| 动作选择、缓存与时间线如何连续？ | [动作选择与播放](controllers-and-playback.md#动作选择与播放) |
| 声音触发成功后由谁接管？ | [声音触发与宿主播放](controllers-and-playback.md#声音触发与宿主播放) |
| 共享 module 何时可供实体绑定？ | [共享产物准备与准入](molang-runtime.md#共享产物准备与准入) |
| 顶层调用何时结束借用并提交效果？ | [Invocation 与效果](molang-runtime.md#invocation-与效果) |
| 跨实体只读输入何时发布、何时失效？ | [完成样本](entity-lifecycle.md#完成样本的发布与结束) |
| 独立编译、迟到结果与 access 由谁关闭？ | [短期执行](molang-runtime.md#短期执行) |

### 边界与权威

- **骨骼输出与 Native 只读借用**：`AnimationProcessor` 合并有序 controller 输出并复位未驱动通道，将局部结果写入 `AnimatedGeoModel` 的 `BoneAttribute`（与 `BakedModel` 共用前序遍历顺序）。Native `ModelState::Extract` 仅在当次同步调用内只读借用该数组，不留存地址、不反写、无 staging 回滚；颜色/透明度/glow 不向后代继承且跨帧保持直至重写或重建（兼容换纹理保留）；`GeoBone` 的命名 glow 初值不可变。`ysm.bone_pivot_abs` 在求值借用内读上次完整的主输出，沿用组件缓存（缺有效输出返回零向量，第一人称手部与 `firstPersonMod` 返回 missing）；第一人称背景直用 `GeoModel` 声明初值。
- **输入、投影与同步**：历史查询读 `SubjectSample` 纯值快照（数值缺席 `NaN`、分类缺席 `null`），远端玩法值读 `PlayerQueryProjection`（网络接纳点按 `Player` 发布，不回查 tracker、不触发求值），两者与实时对象间无全局快照版本。Roaming 为模型作用域必有值 F32（初值 `+0`，写入不受门禁限制）：`LocalPlayer` body 为 producer（主线程 `get` 后按原操作与安装资格更新、上报与落盘，导出非有限值归 `+0` 不改运行时值），远端/投射物/载具为 consumer（外部整批校验无部分写入），第一人称 arm 取 body 交接后按名称交集非消费初始化。远端未就绪前按[玩家状态](../network/player-state.md#远端安装等待与消费)有界交错暂存 Roaming 与 `ysm.sync`，就绪后按序排空（每条 sync 及其衍生动作排空后再写下段，不重试、退役即清）。Config form 只发语义路由与类型化载荷（不传源码），接收端复核 module 后执行本地 handler。

### 前置条件与输入

派生资产按单动画独立访问；target Ready 仅依赖内存完整候选，磁盘持久化不阻塞发布。内置默认模型在启动期完成[必需准备](../model-management/client-resources/default-model.md)；派生物校验见[模型存储](../model-management/storage/overview.md)。

### 结果与保证

#### 时间推进与观察

事件的 `entityTickCount + partialTick` 超过实体此前记录的最大值时，动画时间才前进。世界任务和同步绘制共享同一条时间线，同一会话在同一动画时间最多主推进一次。暂停时 `worldFrame` 递增，仍可检查[安装机会](entity-lifecycle.md#候选与兼容条件)，已有会话不会因此再次主推进。

- 新会话首次计时时重置限频器。模型年龄为零时，先到的 mutable 或 immutable 都能主推进一次。
- 此后只有主姿态能主推进。独立展示遇到限频器放行时，机会留给同一逻辑时刻的主请求。实际玩家按[姿态来源](../integration/overview.md#宿主输入与绘制借用)决定主请求，其他主体沿用 immutable 规则。
- 独立展示先初始化时不发布跨实体世界样本。同一时刻紧接的世界绘制恢复自身姿态，等下次主推进才有普通世界物理采样资格。落点补采也不发布跨实体样本。
- 同帧借用已完成输出无需恢复工作骨。只有重新提取时工作骨已被其他来源覆盖，才按该来源恢复姿态。背包由宿主逐次摆姿，每次按新输入求值。

`EntityAnimation` 分别记录最近主采样的 tick 和动画时间。全部组件 `beginEval` 成功后才接纳跨度，依次分发 `tick`、`update`。首次跨度为零，接纳后失败不回滚。观察、限频跳过与姿态复用都不移动这两条基线。`q.life_time` 从当前 `AnimationSession` 首次计时起算，兼容换纹理沿用。

每次完整安装按[事件初始化顺序](molang-runtime.md#调用许可与预算)执行一次 `player_init`。主推进调 `player_update(true)`。仅重算姿态时调 `player_update(false)`，关闭 ACTION，仍可写变量与 Roaming。若初始化还在等待动作窗口，观察轮跳过该回调。骨骼采样、controller 动画选择与 config read 上限 `CONTEXT`，其余动作入口上限 `ACTION`。共享函数继承入口许可，已发普通动作不回滚。

[世界玩家视觉物理](entity-lifecycle.md#世界玩家视觉物理)的初值只在**主推进同时取得新物理输入**时求一次。独立来源若在年龄零先推进，使用该来源的上下文。即使已做过 `player_init`，关停、等待插值、未推进的观察和单纯落点补采都不能解锁初值。配置就绪后，任一来源复位或推进都用该来源的姿态重求逐样本量。

动画与 coded 修正完成时，控制器和动画的局部环境已退出。[两批参数](molang-runtime.md#共享产物准备与准入)在同一组件借用中读取本轮变量与物理写回前的局部骨。顶层零参，权限取 `CONTEXT` 与本轮许可的交集。展开目标和子步共用一次结果。组件归还、求值结束、轮后本地 sync 与读取清理成功，且原安装仍有效，才组装配置并提交姿态。轮后同步的变量写入留给后续调用。轮后动作只可修改与物理无关的有限打包外观值，求解无需复制工作骨。

### 所有权与时序

世界实体、GUI 预览与第一人称 renderer 各自隔离可变状态；跨主体仅读 canonical world body 最近完成样本，不取目标执行权；各姿态来源隔离 Extract 结果和物理历史，共用时间线。单实体求值、换模与关闭经[执行权交接](entity-lifecycle.md#执行权与任务交接)串行化，不同实体可并行。按[客户端帧执行模型](../client-frame.md#执行权如何归还)，主线程收回世界任务或 GUI 批次的执行权后结束使用（同步绘制回调内立即撤消费资格、延后物理释放），`retire()` 永久终结、`reset`/`reload` 允许重建。

#### 声音与宿主

Instruction 声音、状态声音与 `ysm.play_sound` 共用实体/controller 作用域，仅获准主时间线提交；后端接纳后归[音频子系统](../model-management/audio/overview.md)（target 退休不追溯停播，音频线程不阻塞/I/O）。

### 失败与拒收

单动画失败遵循[局部隔离](../../product-decisions/decisions/animation-isolation.md#bcanimation-failure-is-local)；安装/组件/Extract 失败归[实体失败与恢复](entity-lifecycle.md#失败记忆与恢复)，Molang 失败归[求值失败](molang-runtime.md#求值失败)。

### 证据与依赖

产品语义见[时间语义](../../product-decisions/decisions/animation-sampling.md)、[重复观察隔离](../../product-decisions/decisions/animation-isolation.md)与[脚本同步](../../product-decisions/decisions/script-sync.md)；实时对象直读与联动缺口见[动画问题](../../status/known-issues/animation.md)。

## 设计取舍

- **按动画粒度按需绑定**：不细化到逐帧 streaming，避免调度与校验复杂度超过收益。
- **先整集验证再按需绑定**：省去未播动画准备与局部恢复态。
- **按实体 owner 隔离运行态**：杜绝同模型多实体污染，代价是各 owner 维护私有状态。
- **按实际采样时间求值**：直接按采样时刻算姿态，按 tick 采样再插值留作后续演进。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `AnimatableEntity` | 实体生命周期与角色接入 |
| `EntityAnimation` / `EntityRenderOutputs` | 双时间基线、私有样本草稿与分槽输出 |
| `AnimationProcessor` | 合并有序 controller 输出、通道复位与骨骼驱动 |
| `AnimatedGeoModel` / `BoneAttribute` | 局部骨骼属性数组与 native Extract 只读借用源 |
| `PlayerPoses` / `GeoModelState` | 玩家姿态来源与完成输出的寿命 |
| `EntityExpressionRuntime` | 轮级上下文复用、AOT/解释分发与本地 sync 排空 |
| `SubjectSampleAccess` / `PlayerQueryProjection` | 跨主体完成样本槽与网络玩家不可变投影 |
| `ClientRoamingSession` / `ClientSelectionOwner` | Roaming 投影交接与本地偏好作用域 |

验证与缺口：[Molang 声明验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
