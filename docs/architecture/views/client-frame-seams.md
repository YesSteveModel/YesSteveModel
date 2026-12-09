# 客户端帧流程与宿主接入

本页说明 Minecraft 1.20.1 / Forge 47.4 客户端主线程在一帧内进入 YSM 的时机，以及世界渲染、Iris shadow 与 GUI 的入口关系。接入契约见[宿主输入与绘制借用](../integration/overview.md#宿主输入与绘制借用)，帧状态与顶点提交见[帧状态发布与借用](../rendering/overview.md#帧状态发布与借用)和[顶点输出](../rendering/overview.md#顶点输出与宿主接管)。

## 帧内顺序

世界、shadow、手部与 GUI 按当次条件执行。YSM 在一次 `LevelRenderer.renderLevel` 调用外包住动画派发和归还。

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
| `LevelRenderer.renderLevel` | `AnimationParallelTicker.renderWorld` 在宿主调用前依次遍历载具与其余 owner。每个 owner 准备完成即提交。退出时在 `finally` 汇合剩余任务，再统一提交载具投影、归还连接预算与共享 lease，以及记录资源交付。 |
| 实体 | 玩家经 `RenderPlayerEvent.Pre` 接入，投射物与载具在 `EntityRenderDispatcher.render` 调用具体 renderer 前接入。按需汇合时可就地执行仍在队列中的原任务，随后完成对应 `get`、准备与消费，见[实体任务交接](../animation/entity-lifecycle.md#执行权与任务交接)。 |
| GUI | HUD 纸娃娃与背包人物使用各自 render context。模型列表卡片的帧任务汇合后由主线程绘制。纹理页在绘制界面前串行生成静态缩略图。 |

- **线程协作**：Java worker 在各自的实体更新中执行动画求值与 Extract。玩家本体的物理更新沿用本次动画准入，在骨姿态完成后、Extract 前执行。主线程取得同一次任务的结果，再将 native 顶点输出交给宿主。详见[状态与绘制并发](../rendering/overview.md#状态与绘制并发)。
- **穿戴调试**：选中安装的快照随主样本一起归还。正文借用核对样本身份后绘制线框，随后 HUD 消费同一快照。阴影可先取回已完成姿态，线框只在正文输出。[调试呈现](../rendering/overview.md#视觉物理增量与绘制借用)
- **物理玩家根变换**：主线程在提交该玩家前冻结根输入。骑乘时，对应载具已获派发机会。乘客的根采样可领取或等待载具任务，并在归还后读取旋转。同步更新和 dispatcher 使用同一取样入口。[世界玩家视觉物理](../animation/entity-lifecycle.md#世界玩家视觉物理)
- **共享读写窗口**：任务派发前冻结视图和输入。世界与 GUI 各自等全部读者汇合后，提交已排队的帧副作用和清理。局部关页 seal 可以先设置，实际登记变化等汇合。详见[共享事实读写窗口](../integration/overview.md#共享事实读写窗口)。

## Minecraft 主线程任务

`Minecraft` 事件循环维护主线程任务队列：正常 `runTick` 在 client tick 与 `GameRenderer.render` 前执行 `runAllTasks`，帧首 `progressTasks` 为另一条更早排空的独立队列。

| 提交方式 | 执行时机 |
|---|---|
| 其他线程调用 `execute` / `submit` | 入队等待主线程执行；`submit` 返回 `CompletableFuture` |
| 主线程调用 `execute` / `submit` | 通常立即同步执行；若主线程正在排空队列，嵌套提交改为入队 |
| `tell` | 无论调用线程，始终直接入队 |

排空期间新入队任务可在同次排空执行；`managedBlock` 等待期间也会轮询该队列（客户端启动等待 required 资源即利用该窗口，见[启动与进入世界](../runtime/overview.md#启动与进入世界)）。

## Shadow 与重复绘制

- **Iris shadow 复用**：shadow pass 在主场景天空与地形前通过独立阴影 buffer 调用 `LevelRenderer.renderEntity`。完整本体动画可已由帧首派发，阴影经同一实体入口收回本体执行权后，才开始取用或重算姿态。
- **Context 隔离**：shadow 与主场景可分别 Extract，同帧共享已完成的物理增量。本地玩家第一人称视角下的 shadow pass 使用 mutable context 生成第三人称身体。见[帧状态发布与借用](../rendering/overview.md#帧状态发布与借用)。
- **第一人称手部时机**：普通手部绘制位于 `renderLevel` 之后；启用 Iris shader pack 时，solid 手部提前至世界透明阶段前，translucent 手部按条件位于世界返回附近。YSM 在 `RenderHandEvent` 附加第一人称背景，在 `RenderArmEvent` 成功消费对应手臂后取消该侧宿主绘制，见[宿主输入与绘制借用](../integration/overview.md#宿主输入与绘制借用)。
