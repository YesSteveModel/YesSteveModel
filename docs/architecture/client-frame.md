# 客户端帧执行模型

Minecraft 1.20.1 / Forge 47.4 客户端在世界绘制期间并行更新实体，主线程可以先取回要绘制的实体并消费结果，让其他实体继续求值。修改共享登记要等相关读者全部退出。绘制借用的有效期还受当次宿主调用限制。

## 执行模型与并发不变量

**实体间可并行，同一实体内部串行。** 调度以持有私有更新状态的动画实体为单位。每个实体至多有一个在途更新，下一次更新开始前已收回上一次执行权。一次更新中的安装、动画与 Molang 求值、视觉物理和 Extract 由同一执行者依次完成。执行者只直接修改本实体的私有更新态。两次更新可以换线程，任务交接保证前一次写入对下一执行者可见。

世界本体、独立阴影、小人和背包共用同一实体的动画时间线。各自保留的姿态与物理历史不会增加并发写者。世界实体、GUI 预览实体和第一人称渲染器各自持有独立的可变状态。详见[动画所有权与时序](animation/overview.md#所有权与时序)。

### 执行权如何归还

| 路径 | 交接方式 | 主线程何时可以消费结果 |
|---|---|---|
| 世界实体 | 再次提交前等待前一任务。按需绘制时可就地执行尚未被领取的原任务，仍通过该任务的 `Future.get` 收回执行权 | 收回执行权时任务的 `finally` 已退出，可消费该实体仍有效的结果。世界渲染退出时在 `finally` 汇合其余任务 |
| GUI 模型列表 | 只为当前空闲的预览实体预留一次许可。主线程派出其余卡片，自己执行首卡，原地等待整批退出 | 首卡也保留许可至整批汇合。主线程逐项收回执行权后才发布成功项并绘制 |

两条路径遇中断都先完成交接再恢复中断标志。GUI 的批量 fork-join 只覆盖这批已接纳的帧内计算。世界和 GUI 均不在此等待尚未就绪的资源、网络响应或跨帧编译。任务失败、拒收与重入见[实体执行权与任务交接](animation/entity-lifecycle.md#执行权与任务交接)和[页面与资源 owner](client-presentation/overview.md#页面与资源-owner)。

### 模型管理的发布与资源寿命

[客户端模型管理](model-management/overview.md#客户端对外状态的写窗口)只在客户端 tick 线程的写窗口更新对动画和 GUI 可见的共享状态。写窗口不会与世界动画或 GUI 模型列表的异步更新重叠。后台扫描、下载和准备可以继续，完成结果由主线程接纳。单个实体提前返回时，其他实体仍可依赖这批输入。

[完整安装](animation/entity-lifecycle.md#候选与兼容条件)持有独立的 Ready lease。只要这份 lease 仍有效，[资源层就不会销毁它保留的模型资源](model-management/client-resources/overview.md#引用撤销与物理关闭)。换模或撤权可以改变下一次消费资格，但不会让原资源在求值中途消失。[音频](model-management/audio/overview.md#后端接管与播放终态)由播放后端独立接管，模型 lease 不保证播放可用。

### 哪些访问另有交接

- **跨实体读取**。乘客依赖本帧座位时，载具先提取座位快照，乘客再用快照求值。跨主体查询读取[已发布的完成样本](animation/entity-lifecycle.md#完成样本的发布与结束)，不进入对方正在更新的私有状态。
- **共享事实**。派发前固定本批输入。主线程等相关世界与 GUI 读者全部退出后，才提交归集的网络、同步与安装变更，清理登记并归还共享借用。关页可先用页面私有标志阻止新请求。详见[共享事实读写窗口](integration/overview.md#共享事实读写窗口)。
- **宿主与外部输入**。独占执行权不冻结 `Entity`、`level`、`Minecraft` 或第三方 API。读取实时输入的限制见[线程与生命周期](../status/known-issues/animation.md#context线程与生命周期)。
- **绘制与提交**。主线程收回执行权后，在[当次绘制借用](integration/overview.md#宿主输入与绘制借用)内消费合格输出。外部回调可能改变安装或消费资格。当前 native Render 调用之间串行，单次调用内可并行写入互不重叠的顶点区间，全部返回后才交给宿主。详见[状态与绘制并发](rendering/overview.md#状态与绘制并发)和[帧内借用](native-runtime/jni-and-memory.md#帧内借用)。

## 帧内顺序

下图展示包含世界渲染的一帧。没有世界时也可绘制 GUI。阴影、手部和各个界面按当次条件执行。

```mermaid
flowchart TD
    Tasks["帧首任务队列"] --> Tick["0–10 次 client tick"]
    Tick --> Frame["GameRenderer.render HEAD：帧序号与 profiling 开始"]
    Frame --> Camera["GameRenderer.renderLevel：相机与投影"]
    Camera --> Begin["YSM 派发输入已就绪的任务"]
    subgraph Level["LevelRenderer.renderLevel"]
        Shadow["可选 Iris shadow：阴影实体绘制"] --> World["主场景：天空、地形、实体"]
        World --> Later["后续世界阶段与 Iris 手部"]
        Later --> Composite["可选 Iris 合成"]
    end
    Begin --> Shadow
    Composite --> End["YSM 汇合与共享状态交还"]
    End --> Hand["普通手部路径"]
    Hand --> Gui["HUD、Screen / Overlay"]
    Gui --> Finish["GameRenderer.render RETURN：profiling 结束"]
    Finish --> Present["宿主 blit 与显示"]
```

| 阶段 | YSM 与宿主的交接 |
|---|---|
| Client tick | `ClientTickEvent` START 有界接纳目录与当前连接入站，依次推进选模、存储、需求与资源。END 检查移动输入。预览图在 target Ready 后可离屏绘制并回读像素。 |
| `GameRenderer.render` | HEAD 递增世界本体安装机会使用的帧序号，HEAD 与 RETURN 包围 native profiling 区间（含 GUI，不含前置 tick 与后置 blit）。 |
| `LevelRenderer.renderLevel` | `AnimationParallelTicker.renderWorld` 在宿主调用前派发独立载具，确定物理 LOD，再按骑乘关系派发有乘客的载具和其余实体。派发期间主线程无需等待载具求值。退出时在 `finally` 汇合剩余任务，再统一提交载具投影、归还连接预算与共享 lease，以及记录资源交付。 |
| 实体 | 玩家经 `RenderPlayerEvent.Pre` 接入，投射物与载具在 `EntityRenderDispatcher.render` 调用具体 renderer 前接入。接入时收回该实体执行权，准备并消费绘制结果。 |
| GUI | 渲染帧序号跨越世界与后续 GUI。HUD 小人按清单选择世界或独立姿态，背包人物每次按临时摆姿重求。模型列表卡片整批汇合，主线程逐项收回执行权后发布并绘制。纹理页在绘制界面前串行生成静态缩略图。 |

### 世界物理与展示

- **求解时机**。待求模板与固定资产同样参加帧准入。首次取得新物理输入的主推进在 `coded` 后、归还动画组件前依次求安装初值和本轮参数。清理、同步与安装复核通过后才组装配置、按来源建世界并求解，随后执行 Extract。主线程在帧首与同步请求时观察全局开关，关闭会撤销未展示来源的样本资格，保留安装配置。
- **穿戴调试**。选中安装的世界槽在成功步后读取一次快照。共享阴影可先取回完成姿态，只有正文借用核对样本身份后绘制线框。同步收尾、异步汇合与延迟续行都在主线程的 `WorldEntityUpdates.finishUpdate` 核对本轮[观察结果](rendering/overview.md#穿戴物理调试叠加)。记录时间包含等待交回的时间，交回不依赖正文绘制或 HUD。
- **物理玩家根变换**：主线程在提交前采集玩家插值位置、宿主偏移和身体变换。需要座位姿态时，玩家任务等载具提取完成后才开始，用本帧座位快照组合物理根。独立阴影与独立小人同样使用世界根。背包只取展示原点与本次身体角，摆姿按传入插值读取，传入 1 时计时取实际帧插值。详见[世界玩家视觉物理](animation/entity-lifecycle.md#世界玩家视觉物理)。

## Minecraft 主线程任务

正常情况下，`Minecraft.runTick` 先排空独立的 `progressTasks` 队列，再在 client tick 与 `GameRenderer.render` 前通过 `runAllTasks` 执行主线程任务。

| 提交方式 | 执行时机 |
|---|---|
| 其他线程调用 `execute` / `submit` | 入队等待主线程执行。`submit` 返回 `CompletableFuture` |
| 主线程调用 `execute` / `submit` | 通常立即同步执行。若主线程正在排空队列，嵌套提交改为入队 |
| `tell` | 无论调用线程，始终直接入队 |

排空期间新入队任务可在同次排空执行。`managedBlock` 等待期间也会轮询该队列（客户端启动等待 required 资源即利用该窗口，见[启动与进入世界](runtime/overview.md#启动与进入世界)）。

## Shadow 与重复绘制

- **Iris shadow 复用**：shadow pass 在主场景天空与地形前通过独立阴影 buffer 调用 `LevelRenderer.renderEntity`。世界渲染开始时可能已派发本体更新，阴影经同一实体入口收回本体执行权后，才开始取用或重算姿态。
- **Context 隔离**：仅本地第一人称且清单允许时，阴影同步求独立的第三人称姿态。其他阴影与正文共用世界求值上下文和同一份完成输出，先到的阴影可触发世界更新。两者按各自绘制上下文提交。见[帧状态发布与借用](rendering/overview.md#帧状态发布与借用)。
- **第一人称手部时机**：普通手部绘制位于 `LevelRenderer.renderLevel` 之后。启用 Iris shader pack 时，solid 手部提前至世界透明阶段前，translucent 手部按条件位于世界返回附近。YSM 在 `RenderHandEvent` 附加第一人称背景，在 `RenderArmEvent` 成功消费对应手臂后取消该侧宿主绘制，见[宿主输入与绘制借用](integration/overview.md#宿主输入与绘制借用)。
