# 客户端帧执行模型

Minecraft 1.20.1 / Forge 47.4 客户端在世界绘制期并行更新实体：主线程按需取回待绘实体消费结果，其余继续求值；改共享登记须等读者全退；绘制借用受当次宿主调用窗口约束。

## 执行模型与并发不变量

**实体间可并行，同一实体内部串行。** 调度以持私有更新态的动画实体为单位：每实体至多一在途更新，下次开始前收回上次执行权；单次更新的安装、动画/Molang、视觉物理与 Extract 由同一执行者依次完成，仅写本实体私有态；跨更新换线程由任务交接保可见性。

世界本体、独立阴影、小人与背包共同一实体动画时间线（各自姿态与物理历史不增写者）；世界、GUI 预览与第一人称渲染器各自持有独立可变态。见[动画所有权与时序](animation/overview.md#所有权与时序)。

### 执行权如何归还

| 路径 | 交接方式 | 主线程消费时机 |
|---|---|---|
| 世界实体 | 再提交前等前任务；按需绘可就地跑未领原任务，仍经 `Future.get` 收权 | 收权时 `finally` 已退即可消费；世界渲染退出 `finally` 汇合余任务 |
| GUI 模型列表 | 仅为当前空闲预览实体预留许可；主线程派余卡并自跑首卡，原地等整批退 | 首卡保许可至整批汇合；主线程逐项收权后发布成功项并绘制 |

两路径遇中断均先完交接再恢复标志。GUI fork-join 仅覆已接纳帧内计算；世界与 GUI 均不在此等未就绪资源、网络或跨帧编译。失败、拒收与重入见[实体执行权与任务交接](animation/entity-lifecycle.md#执行权与任务交接)和[页面与资源 owner](client-presentation/overview.md#页面与资源-owner)。

### 模型管理的发布与资源寿命

[客户端模型管理](model-management/overview.md#客户端对外状态的写窗口)仅在 client tick 写窗口更新对动画/GUI 可见的共享态，与异步更新不重叠；后台扫描/下载/准备可并发，结果由主线程接纳。

[完整安装](animation/entity-lifecycle.md#候选与兼容条件)持独立 Ready lease，有效期内[资源层不毁模型资源](model-management/client-resources/overview.md#引用撤销与物理关闭)；换模或撤权仅改下次资格，不令在途失源。[音频](model-management/audio/overview.md#后端接管与播放终态)由播放后端独立接管，模型 lease 不保播放可用。

### 哪些访问另有交接

- **跨实体读**：乘客需本帧座位时，载具先提座位快照供其求值；跨主体查询仅读[已发布完成样本](animation/entity-lifecycle.md#完成样本的发布与结束)，不触对方在途私有态。
- **共享事实**：派发前固定输入；主线程等世界与 GUI 读者全退后提交归集的网络/同步/安装变更、清登记并还共享借用（关页可先私有标阻新请求）。见[共享事实读写窗口](integration/overview.md#共享事实读写窗口)。
- **宿主与外部输入**：独占执行权不冻 `Entity`/`level`/`Minecraft` 或第三方 API；限制见[线程与生命周期](../status/known-issues/animation.md#context线程与生命周期)。
- **绘制与提交**：主线程收权后于[当次绘制借用](integration/overview.md#宿主输入与绘制借用)消费输出（回调可改安装/资格）。native Render 调用间串行，单次内并行写互不重叠区间，全返交宿主。见[状态与绘制并发](rendering/overview.md#状态与绘制并发)与[帧内借用](native-runtime/jni-and-memory.md#帧内借用)。

## 帧内顺序

含世界渲染的一帧（无世界仍可绘 GUI；阴影、手部与界面按条件执行）：

```mermaid
flowchart TD
    Tasks["帧首任务队列"] --> Tick["0–10 次 client tick"]
    Tick --> Frame["GameRenderer.render 最外层入口，开启帧序号与 profiling"]
    Frame --> Camera["GameRenderer.renderLevel：相机与投影"]
    Camera --> Begin["YSM 派发输入已就绪的任务"]
    subgraph Level["LevelRenderer.renderLevel"]
        Shadow["可选 Iris shadow：阴影实体绘制"] --> World["主场景：天空、地形、实体"]
        World --> Later["后续世界阶段与 Iris 手部"]
        Later --> Composite["可选 Iris 合成"]
    end
    Begin --> Shadow
    Composite --> End["YSM 汇合与共享状态交还"]
    End --> A["特效 A：世界深度仍有效"]
    A --> Hand["AFTER_LEVEL 与可选普通手部路径"]
    Hand --> B["特效 B：从当前颜色重新起算"]
    B --> Color["可选 Oculus 尾部色域转换"]
    Color --> Gui["HUD、Screen / Overlay"]
    Gui --> Finish["最外层 finally，结束 profiling"]
    Finish --> Present["宿主 blit 与显示"]
```

| 阶段 | YSM 与宿主交接 |
|---|---|
| Client tick | `ClientTickEvent` START 有界接纳目录与连接入站，推选模/存储/需求/资源；END 查移动输入；预览图 Ready 后离屏绘并回读 |
| `GameRenderer.render` | MixinExtras 0.4.1 的 `@WrapMethod` 包住整次调用。最外层先置重入标记再增世界本体安装帧号，退出时在 `finally` 结束 native profiling 并复位（含 GUI，不含 tick 与 blit） |
| `LevelRenderer.renderLevel` | `AnimationParallelTicker.renderWorld` 调宿主前先派独立载具、定物理 LOD，再按骑乘序派余下载具与实体（不等载具）；`finally` 汇合余任务，提交载具投影、还连接预算与共享 lease 并记交付 |
| 实体 | 玩家经 `RenderPlayerEvent.Pre`、载具/投射物于 `EntityRenderDispatcher.render` 前收权准备并消费 |
| GUI | 渲染帧号跨世界与 GUI；HUD 小人按清单选世界或独立姿，背包按摆姿重求；列表整批汇合后逐项发布绘制；纹理页绘前串行生缩略图 |

### 世界特效窗口

`GameRenderer.render`、`renderZoomed` 与 `Minecraft.grabPanoramixScreenshot` 各建 `renderLevel` 独立作用域（全景六面、缩放与嵌套可共帧号但各持候选与释放责）。入口领单次令牌供本次 A/B 局部取回；未包装直调无权读写父调用数据；派发至汇合间拒递归派发。

世界令牌隔离绘制。位置、排序、帧借用和计划随世界调用结束。[FULL 目标的程序和图像](rendering/overview.md#特效设备服务)按目标寿命保留。启动时由[主线程任务](runtime/overview.md#客户端资源调度)分批推进，启动后由最外层 `GameRenderer.render` 入口重开预算并推进，菜单空帧亦然。嵌套、缩放、全景和换代均不续额。A/B 只借用当前代已完成的静态结果。

派发前固定视图/投影、双精度相机位与光影态；地形雾于非阴影 `AFTER_ENTITIES` 复制（无效清零）。世界收回可无正文交镜头；正文在借用内复几何与材质，回调返且复核接管成功才确认；两输入独立保活，世界与汇合正常结束才进 A。

A 在 `AFTER_LEVEL` 与手部清深度前执行；B 在手部两分支汇合后、尾部 `ProfilerFiller.pop` 前执行（先于 Oculus 尾转换），用世界矩阵复核原世界、资格与[主目标存储](rendering/effects-gl-state.md#设备与附件)。全景以 `Screenshot.grab` 临时目标为准。仅 A 选 B 工作才留跨手部输入；A/B 各自保护[宿主状态](rendering/effects-gl-state.md#宿主状态)，异常/早退由外层结清所有权，宿主异常原样传播。

[开发采集](../development/render-trace.md)在外帧预算重开前领取帧号并有限收取往帧端点。设备冷窗口仍早于原生帧标记。帧外缩放、全景保留上次外帧号及帧外标志，首帧前记 0。每次受保护调用单独领号并保存父调用，阶段号随作用域归还。

### 世界物理与展示

- **求解时机**：模板与固定资产同参帧准入；首取新物理输入的主推进在 `coded` 后、还动画组件前求初值与本轮参数，校验过则组配置、建世界求解并 Extract。主线程在帧首与同步请求查全局开关，关撤未展示样本资格而留配置。
- **穿戴调试**：选中世界槽成功步后读快照；共享阴影可先取完成姿，仅正文核样本身份后绘线框；同步/异步/延迟收尾均于主线程 `WorldEntityUpdates.finishUpdate` 核[观察结果](rendering/overview.md#穿戴物理调试叠加)（计时含等交回，不依正文/HUD）。
- **物理根**：主线程提交前采插值位、宿主偏与体变换；需座则等载具 Extract 后用本帧座快照组根；独立阴影/小人同世界根；背包取展示原点与体角（摆姿按传入插值，传 1 时计时取实际帧插值）。见[世界玩家视觉物理](animation/entity-lifecycle.md#世界玩家视觉物理)。

## Minecraft 主线程任务

`Minecraft.runTick` 先排空 `progressTasks`，再于 tick 与 `GameRenderer.render` 前经 `runAllTasks` 跑主线程任务：

| 提交方式 | 执行时机 |
|---|---|
| 他线程 `execute`/`submit` | 入队等主线程执行（`submit` 返 `CompletableFuture`） |
| 主线程 `execute`/`submit` | 通常同步执行；正排空队列时嵌套改入队 |
| `tell` | 无论调用线程恒入队 |

排空期新入队可同轮执行；`managedBlock` 等待期亦轮询队列（启动等 required 资源即借此，见[启动与进入世界](runtime/overview.md#启动与进入世界)）。

## Shadow 与重复绘制

- **Iris shadow 复用**：shadow pass 于主场景前经独立 buffer 调 `LevelRenderer.renderEntity`，经同实体入口收回已派发本体执行权再取用或重算。
- **Context 隔离**：仅本地第一人称且清单允许时阴影同步求独立第三人称姿；其余与正文共世界上下文与完成输出（先到阴影可触发更新），按各自上下文提交。见[帧状态发布与借用](rendering/overview.md#帧状态发布与借用)。
- **FP 手部时机**：普通手部在 `LevelRenderer.renderLevel` 后；启 Iris shader 时 solid 提前至透明阶段前，translucent 在世界返回附近。`RenderHandEvent` 附 FP 背景，`RenderArmEvent` 成功消费手臂后取消该侧宿主绘制（见[宿主输入与绘制借用](integration/overview.md#宿主输入与绘制借用)）。
