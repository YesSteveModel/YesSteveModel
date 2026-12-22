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

- **骨骼输出与 Native 只读借用**：`AnimationProcessor` 合并有序 controller 输出并复位未驱动通道，结果写入 `AnimatedGeoModel` 的 `BoneAttribute`（与 `BakedModel` 共用前序骨序）。Native `ModelState::Extract` 仅在当次同步调用内只读借用该数组，不留存地址、不反写、无 staging 回滚；颜色/透明度/glow 不继承、跨帧保持至重写或重建（兼容换纹理保留）。`ysm.bone_pivot_abs` 读上次完整主输出（缺有效输出返零向量，第一人称手部与 `firstPersonMod` 返 missing）。
- **输入、投影与同步**：跨主体历史读 `SubjectSample` 纯值快照，远端玩法读 `PlayerQueryProjection`（网络接纳点按 `Player` 发布，不回查 tracker、不触发求值），两者与实时宿主对象无全局快照版本。Roaming 为模型作用域必有值 F32（初值 `+0`，写入不受门禁限制）：`LocalPlayer` body 为 producer（导出非有限值归 `+0` 不改运行时值），远端/投射物/载具为 consumer（整批校验无部分写入），第一人称 arm 按 body 交接名称交集非消费初始化。远端就绪前按[玩家状态](../network/player-state.md#远端安装等待与消费)有界交错暂存 Roaming 与 `ysm.sync`，就绪后按序排空（每条 sync 及其衍生动作排空后再写下段，不重试、退役即清）。Config form 仅发语义路由与类型化载荷（不传源码），接收端复核 module 后执行本地 handler。

### 前置条件与输入

派生资产按单动画独立访问；target Ready 仅依赖内存完整候选，磁盘持久化不阻塞发布。内置默认模型在启动期完成[必需准备](../model-management/client-resources/default-model.md)；派生物校验见[模型存储](../model-management/storage/overview.md)。

### 结果与保证

#### 时间推进与观察

`entityTickCount + partialTick` 严格超过实体历史最大值时，动画时间才主推进。世界任务与同步绘制共用同一时间线，同一会话在同一动画时间至多主推进一次；暂停时 `worldFrame` 递增以检查[安装机会](entity-lifecycle.md#候选与兼容条件)，不触发主推进。

- 新会话首次计时重置限频器；模型年龄为零时，先到的 mutable 或 immutable 来源均可主推进一次，此后仅[主姿态来源](../integration/overview.md#宿主输入与绘制借用)可主推进（独立展示遇到限频放行须留给同刻主请求；独立展示年龄零初始化与落点补采均不发布跨实体样本）。同帧复用已完成输出无需恢复工作骨，仅重新 Extract 且工作骨被其他来源覆写时按来源恢复；背包逐次按新输入求值。
- `EntityAnimation` 维护最近主采样的 tick 与动画时间基线，全部组件 `beginEval` 成功后才接纳跨度并依次分发 `tick`、`update`（首次跨度为零，接纳后失败不回滚；观察、限频跳过与复用不移基线）。`q.life_time` 自当前 `AnimationSession` 首次计时起算，兼容换纹理沿用。
- 每次完整安装按[初始化顺序](molang-runtime.md#调用许可与预算)执行一次 `player_init`；主推进调 `player_update(true)`，观察重算调 `player_update(false)`（关 ACTION，仍可写变量/Roaming；初始化待决时观察跳过）。骨骼采样、物理/特效参数与条件、controller 动画选择及 config read 上限 `CONTEXT`，其余动作入口上限 `ACTION`（共享函数继承入口许可，已发普通动作不回滚）。
- [世界玩家视觉物理](entity-lifecycle.md#世界玩家视觉物理)初值仅在**主推进且取得新物理输入**时求一次（关停、等待插值、观察与单纯落点补采均不解锁）；动画与 coded 修正退出后，[两批物理参数](molang-runtime.md#共享产物准备与准入)在同一组件借用内读取本轮变量与物理写回前的局部骨（权限取 `CONTEXT ∩ 本轮许可`）。组件归还、轮后本地 sync 与清理全成功且原安装有效，才组装配置并提交姿态；轮后动作修改物理相关工作骨会与已采样的物理基准脱节。

#### 世界特效采样

世界玩家、载具与投射物仅在承接世界更新且实际主推进时采样（阴影代领只完成原一次；独立展示无特效动作与采样资格，不可见主体主推进仍计时；限频恢复按距上次成功采样的动画秒数推进，不推演中间边沿）。主线程在世界任务分发前固定暂停状态，暂停期关闭特效动作与采样（消费端仍可读旧样本，配置与会话变更仍可撤销）。

动画、coded 修正与物理参数完成后，在同一组件借用内按序执行：淘汰到期脉冲 → 按声明序判条件（假→真锁存双精度世界坐标并先求 `startup` 后求首次 `dynamic`，持续真仅更 `dynamic`，转假销毁）→ 按调用序接纳新脉冲 → 按创建序更新旧脉冲。条件与各脉冲各自计时持参；观察复用[已交回样本](entity-lifecycle.md#世界特效交接)并保持原年龄。

[世界预设](../rendering/effects-pipeline.md#入口选择)沿用同一条件与脉冲序列。参数求值按[模型声明](../../standards/model-schema/assets-and-validation.md#模型特效)的字段序，写入偏移按固定程序布局，两者可以不同。非有限值逐分量取声明默认值，有限结果在求值阶段限幅或归约角度。星芒实例只保留样式，骨姿和投影随本次绘制重取。预设分项撤销会清掉待处理请求与存活实例，单关泛光只撤其发光输出，保留年龄和启动值。

成功提交时连同空样本也记住采样设置，否则仅靠正文贴图发光的主体能在暂停时凭新开关补出光。观察沿用该授权，按主体与分项分别比对撤销计数，期间关再开也丢弃相应旧输入。镜头各通道保留胜者原始强度，在各段写参数时才按本段上限钳位，改上限不重选、不重算。

### 所有权与时序

世界实体、GUI 预览与第一人称 renderer 各自隔离可变状态；跨主体仅读 canonical world body 最近完成样本，不取目标执行权；各姿态来源隔离 Extract 结果与物理历史、共用时间线。单实体求值、换模与关闭经[执行权交接](entity-lifecycle.md#执行权与任务交接)串行化，不同实体可并行。按[客户端帧执行模型](../client-frame.md#执行权如何归还)，主线程收回世界任务或 GUI 批次后结束使用（同步绘制回调内立即撤消费资格、延后物理释放），`retire()` 永久终结，`reset`/`reload` 允许重建。

#### 声音与宿主

Instruction 声音、状态声音与 `ysm.play_sound` 共用实体/controller 作用域，仅获准主时间线提交；后端接纳后归[音频子系统](../model-management/audio/overview.md)（target 退休不追溯停播，音频线程不阻塞/I/O）。

### 失败与拒收

单动画失败遵循[局部隔离](../../product-decisions/decisions/animation-isolation.md#bcanimation-failure-is-local)；安装/组件/Extract 失败归[实体失败与恢复](entity-lifecycle.md#失败记忆与恢复)，Molang 失败归[求值失败](molang-runtime.md#求值失败)。

### 证据与依赖

产品语义见[时间语义](../../product-decisions/decisions/animation-sampling.md)、[重复观察隔离](../../product-decisions/decisions/animation-isolation.md)与[脚本同步](../../product-decisions/decisions/script-sync.md)；实时对象直读与联动缺口见[动画问题](../../status/known-issues/animation.md)。

## 设计取舍

- **按动画粒度按需绑定 + 先整集验证**：省去未播动画准备与逐帧 streaming 调度复杂度。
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
