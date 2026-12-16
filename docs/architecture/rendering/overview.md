# 渲染设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

CPU 渲染管线将已验证模型几何与骨骼姿态转换为 Minecraft 可提交的顶点数据。Java 侧选择纹理、绘制状态与宿主输出路径；native 侧执行几何烘焙（bake）、帧状态提取（extract）与顶点计算（render）；缓冲上传与 draw 调用交由 Minecraft 或 Iris 完成。

## Seam Contract

- 获取可消费的几何、帧状态或 locator：[帧状态发布与借用](#帧状态发布与借用)。
- 将顶点交给宿主 consumer 并裁决宿主接管：[顶点输出与宿主接管](#顶点输出与宿主接管)。

### 共同规则

适用范围：本页两项交接。

#### 本地呈现边界

本机显隐开关见[本地呈现决策](../../product-decisions/requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)，仅影响本机呈现。本机 body 生产与绘制许可分离：屏蔽自身时 body 仍可推进动画，第一人称手臂结束使用，恢复时按 body 实际安装重配对。[一致渲染需求](../../product-decisions/requirements/req-render-model-consistently.md#reqrender-model-consistently)要求受支持路径视觉等价，内部 `BakedModel`、schedule 与序列化 cache 不构成公开格式。Renderer 经模型管理 lease 保活共享资源，不另建 target cache 或独立引用计数。

```mermaid
flowchart LR
    Content["模型几何与基础纹理"] --> Bake["bake：不可变几何"]
    Bake --> Extract["extract：帧状态"]
    Pose["实体动画姿态"] --> Extract
    Extract --> Render["render：顶点输出"]
    Context["绘制元数据与输出区间"] --> Render
    Render --> Host["Minecraft 或 Iris 提交"]
```

| 阶段 | 输入 | 输出与边界 |
|---|---|---|
| Bake | 几何、基础纹理 alpha、UV 约定与选项 | 不可变几何与前序骨骼映射；不传纹理，不算动画 |
| Extract | 已烘焙几何与实体 `BoneAttribute` | 帧状态、借用 view、locator 与调度计划；不生顶点 |
| Render | 有效帧状态、矩阵光照上下文、顶点布局与输出区间 | 成功后交给宿主 consumer；不改动画，不提交 draw |

#### 几何烘焙、分区与缓存归属

Model Schema、`BakedModel`（只读运行期对象）与 Serialized cache（依赖机器 SIMD 与 ABI 的可删派生物）三者独立。Renderer 仅向[模型存储](../model-management/storage/derived-artifacts.md)提供 bake profile（版本、ABI、SIMD、UV、选项），内容身份归存储层；cache 校验或 SIMD 不匹配直接拒绝不迁移。

稳定前序骨骼遍历约束 Java/native 层级；每 `CubeGroup` 归属单骨骼与单逻辑分区。基础纹理 UV 采样决定 alpha 分类（全透面省略，二值透明归透明分区，版本化 UV 在分类前确定）。内部名 `cutout` 表示不透明 opaque：

| 逻辑分区 | 映射语义 |
|---|---|
| `cutout` / `cutout_no_culling` | 不透明：前者允许背面剔除，后者保留正反两面 |
| `translucent` / `translucent_culling` | 透明：前者保留正反两面，后者保留烘焙绕序下的反向完整 cube 语义 |

#### 状态与绘制并发

- 同一 `ModelState` 的 Extract/Render/resize/释放串行；不同实体的 Java 动画求值与 Extract 并行。
- 当前 `NativeRenderer` 共享 `ParallelExecutor`、translucent scratch 与 fallback 缓冲，故 `Render` 调用侧目前全局串行（拆共享可变态后可放开多实体并发）。
- 世界按需取回单个实体，GUI 模型列表在整批退出后发布并注册纹理。两条路径的执行权与共享读者交接见[客户端帧执行模型](../client-frame.md#执行权如何归还)。

### 帧状态发布与借用

**前置条件与输入**

帧结果仅在原负责方、原安装、对应输出槽与兼容 `RenderContext` 下有效；安装替换、撤销或 hook 改许可后须重新核验资格，不凭可达 view 或已完成任务复用旧资格。

**结果与保证**

Extract 通过后按三阶段契约交付帧状态、借用 view、locator 与调度计划。前序遍历遇非有限值或零缩放跳过整棵子树；隐藏当前几何影响本骨骼与 locator，隐藏子级保留当前骨骼跳过后代；颜色/透明/glow 不继承，非法 packed 值直接失败。

#### 几何与可见面

Cube 完整性按原始六面判断（正/负尺寸完整块要求三轴同正/同负，零厚度不具剔除资格）：

| 几何条件 | 可见面规则 |
|---|---|
| 完整且全不透明正尺寸块 | 背面剔除 |
| 完整负尺寸块（含三轴镜像） | 正面剔除（保描边外壳），不因透明改变 |
| 不完整块或透明正尺寸块 | 保留可见背面 |

一/二轴镜像及从内部向外观察不在保证范围内。

#### 局部根提取与第一人称配对

`extractSubtree()` 接收合法根索引与完整同序属性，忽略根外祖先变换、隐藏与无效属性；越界或长度不匹配失效。第一人称按 target 与 `GeoModel` 维护 `LeftArm`/`RightArm`/`Background` 三槽（左右手读共享纯动画属性，缺一侧根骨骼仅影响该侧；背景读声明初始属性；`PreparedPart` 绑定安装/几何/部位/revision 不保活资源）。本体结果交回主线程与 client tick 均对齐手臂，新手臂按本体实际 FULL 请求取独立 Ready lease；旧本体合法但当前拒新 lease 时，旧本体继续画、手部交回宿主。

每次绘制刷新矩阵、光照和相机。世界玩家先按实际请求选择求值来源，再携带本次 pass 借用完成的姿态。仅本地玩家第一人称主世界身体可让渡外部第一人称动画。

| 路径 | 槽位与执行 |
|---|---|
| 世界正文、共享小人与共享阴影 | 共用世界完成输出，帧首任务或首个合格同步请求生成，插入独立展示不使它失效 |
| 背包 | 独立槽，每次摆姿重求并提取，同帧后续请求沿用本槽已完成的局部物理增量 |
| 独立小人、本地第一人称独立 Iris 阴影 | 各有独立槽，按请求同步生成，同帧重复观察复用 |
| 其他 level 实体 / firstPersonMod | 前者按原 immutable 资格调度，后者走 mutable 纯动画 |
| GUI 预览 / 独立 hand | GUI 同帧复用（列表走专属许可），hand 沿 level immutable 局部提取，背景不推进 |

共享小人和阴影可以先于正文请求世界姿态。共享只复用已完成的骨与定位结果，绘制参数和回调仍取各自 pass。独立展示改写了工作骨时，后续必须重新提取的世界请求先恢复姿态，恢复不重放已提交动作。

#### 载具座位与物理根

载具按骨名绑定座位。`PassengerLocator` 对应首位，`PassengerLocator2` 对应第二位，后续依此类推。编号只接受无前导零的 ASCII 十进制数，避免多个名字占用同一座位。骨骼排序、缺号和临时隐藏都不改变其他乘客的座位。定位骨未出现在本次 Extract 的有效列表中时，乘客保留宿主骑乘位置，不能读取缓冲中残留的旧矩阵。

载具几何和座位共用模型空间，载具绘制根保持单位缩放。单独缩放几何会让座位偏离船体，偏差随定位骨到原点的距离增大。

载具任务复制定位骨的累积矩阵并移到 pivot。用载具绘制偏航转入和转出模型空间后，再扣除宿主骑乘高度。dispatcher 应用一次完整座位变换和对应法线矩阵。玩家 renderer 只应用身体局部变换、载具倾斜补偿和局部高度微调。

物理根用同一组合矩阵的平移加上双精度世界位置与宿主偏移。刚性朝向保留变换后的前向，并用上方向正交化。非均匀缩放、剪切和镜像保留在绘制矩阵中。玩家自身的 `widthScale` 和 `heightScale` 只作用于显示模型和调试线框。

#### 视觉物理增量与绘制借用

世界玩家的 Extract 在只读动画属性上合成 `BonePhysicsDelta`。`ysm-gfx` 只接收骨序及骨局部平移和旋转数组，求解器、角色世界和物理资产由实体会话持有。各来源仅叠加自己的样本。预览和独立第一人称走纯动画提取。

渲染器只缓存空闲的根变换暂存。宿主回调可在同一线程重入，因此取用前先移出缓存，采样异常或栈深失衡时丢弃该份暂存。骑乘时复制身体矩阵交给玩家任务，后续实体可以立即复用矩阵栈和四元数。

`GeoRenderData` 记录提取时使用的样本身份。新借用时核对安装、帧号、来源输出版本、原生状态和仍可用的物理样本。重提取前先撤销旧版本，兼容纹理重绑清空全部槽的完成输出。包事件在绘制回调内撤销样本后，当前绘制仍由宿主的取消、接管与安装有效性检查收尾。随后发起的正文或阴影根据当前样本重新决定 Extract 的骨输入。纹理卡发布仍以本体绘制成功或模型 hook 接管为准。[世界玩家视觉物理](../animation/entity-lifecycle.md#世界玩家视觉物理)

#### 穿戴物理调试叠加

`/ysmclient physics debug [<target>]` 在本客户端选择一名世界玩家。缺省或 `@s` 选择自己，也可用玩家名、UUID 或实体 ID 寻址。引号内按玩家名匹配，可选中名为 `off` 的玩家。`debug off` 停止采样与叠加。F3+B 独立控制玩法碰撞箱。

只有世界第三人称正文借用的样本与选中安装的世界主样本一致时才提交线框，复用本次模型根变换与显示缩放。HUD 读取同一来源，独立展示不补读。无有效样本时显式标明缺席，只保留静态标识、拓扑和碰撞许可。求解故障释放世界与监听器，已选安装仍可报告缺样本，直到改选、关闭或安装退役。

- [完成快照](../native-runtime/overview.md#视觉物理资产与实体世界)给出限长后的世界重力、有效质量、安装扭转与摆角窗、当步锥半角和 A 端标架。参数化目标的静态定义可缺少这些值。体阻尼显示为每秒衰减率。回正目标变换在约束空间，动画目标轴在线框中随 A 端标架显示。平移窗乘 A 端尺度，距离窗已含两端尺度，角度以度显示。复位仅显示起姿，角限求解保证从完成推进起适用。
- 作者开关与参与状态分列。刚体按作者关闭、零尺度、隐藏取首个停用原因，约束按自身关闭、端点不可用取首个。停用时只预览动画体心和锚点、距离窗及采样参数，不显示求解测量、目标变换或限位线框。
- 体对静态许可独立于参与状态。暂停改选玩家或复位后，已有样本的接触标为未采样。该选择下成功推进后才区分无流形、预测接触与实际接触。复用和翻页沿用原观测。

在 `/ysmclient physics` 下用 `select node <id>`、`select pair <a> <b>` 或 `select constraint <id>` 选中并高亮条目。参数接受从 0 开始的索引和名称，支持 Tab 补全。数字名称可加引号，重名时用索引定位。用 `layers all|bodies|joints|limits|contacts` 切换线框，`page next|prev|<n>` 翻阅 HUD。

`/ysmclient physics record start [<target>] [<samples>]` 借用同目标的调试选择，或临时选择该玩家。其他目标或[尚未结束的写出](../runtime/overview.md#穿戴录制写出)阻止新录制。`record stop` 请求封口，`record status` 查询当前或最近回执。用法与字段见[视觉物理录制与离线诊断](../../snapshot-release-notes/physics-recording.md)。

`PhysicsDebugController.observe` 在主线程先等待该实体已有任务，复核连接、实际玩家、安装和世界槽的采样能力。允许模板待求与全局暂关。已停用的安装或世界槽即使仍选中也拒绝新观察。登记时从实际发布角色、目标、已验证定义摘要及烘焙布局投影只读表。兼容重绑保留观察。借用手动选择不改过滤与页码，临时选择可由同目标的显式调试命令接管。

| 路径 | 独占更新窗口内保留的数据 |
|---|---|
| 未调试 | 供 Extract 与绘制借用的现有结果，不读取诊断快照 |
| 仅调试 | 同令牌成功世界样本的快照与接触。暂停开启时可读取旧姿态，接触仍未采样 |
| 已登记观察 | 成功的世界复位与推进在同一快照附阻尼前重力倍率，并在下次更新覆写前复制[当轮播放](../animation/controllers-and-playback.md#播放状态)、coded 后全骨局部姿态及实际写回增量。记录求解根朝向，位移在世界轴以双精度求差后降精度，首条与复位无位移 |

主线程在[执行权归还](../client-frame.md#执行权如何归还)时取走该安装的唯一结果，核对观察标识与令牌。成功项还须匹配当前维度、传送事件、物理启用期和样本身份。相对帧号取请求帧减登记帧，允许重复或跳号。经过时间从登记计至交回，独立于世界步长。前一帧的暂停读数、成功等待、复用和独立来源样本不投递。

世界输入拒收逐次交回。任意来源导致的安装失败以及世界槽创建或求解故障，以终结事件结束。独立槽自身故障不影响观察。合格样本缺必要诊断时先于接纳结束，已完成的求解仍有效。接收端只在主线程消费脱离借用的值，可返回 `false` 停止接收。主动停止先按登记标识撤销接收资格，再等待任务。关闭、换目标、替换、退役与离开连接通知原接收端。解除临时选择须在共享读窗口后复核原令牌与手动持有。

**所有权与时序**

#### 资源与状态

`BakedModel` 跨实体共享；`ModelState` 保活底层 backing 并独占姿态与调度。Java 侧 `BonePoseView` 与 locator 为纯借用 view，Extract 后不留输入 `BoneAttribute`。下一次 Extract、`invalidate` 或 `close` 前须结束旧 view 消费——Java 引用可达不延长 native 地址有效期（内存安全边界）。`GeoRenderData` 绑定负责方与安装，`consumePrepared` 同窗口借用并在 hook 返回后复核资格；回调触发 reset/retire 立即撤销资格，借用退出后物理释放。

**失败与拒收**

**先撤后发**：`GeoModelState.extract()` 先撤销 Java 消费资格，JNI 入口先清 native valid 标志；层级遍历、调度构建、JNI 写回与 Java 后置校验全通过才发布，任一步失败保持不可消费。成功 draw 或纯输出拒绝不撤销姿态；状态损坏则撤销。

**证据与依赖**

依赖[实体执行权](../animation/entity-lifecycle.md#执行权与任务交接)与[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)。

### 顶点输出与宿主接管

**前置条件与输入**

帧状态须满足[帧状态发布与借用](#帧状态发布与借用)资格。三正交维度决定输出：Java `RenderType` 选宿主状态与 consumer，native context 表绘制环境（Iris shadow 属环境非 `VertexKind`），`VertexKind` 选顶点布局。

**结果与保证**

绘制接管使用当次本体更新结果：玩家本体缺有效输出跳帧防闪现；载具/投射物失败交回宿主一次（鱼漂用零俯仰样本，退休跳过并告警一次）；第一人称左右手成功（含合法空几何）取消该侧宿主手臂，缺根保留宿主；hook 返回后复核借用，若退休实体则在借用退出后释放安装。

#### RenderType、context 与 VertexKind

| 路径 | 选择与交接 |
|---|---|
| Vanilla / Iris direct | Consumer 暴露 `VertexBufferAccessor` 且匹配 `NEW_ENTITY` 或 Iris 布局；native 成功后直接推进区间 |
| Fallback（`FallbackVertexWriter`） | 无 accessor 或未知布局；native 成功后完整回放至原 `VertexConsumer` |

- RGB 按 `round(parent * bone / 255)`，不透明保留上层 alpha，透明乘骨骼 alpha；glow `-1` 沿用上层光照，`0–15` 覆盖双光照；双面背面反转法线，非保角重归一化，PBR 切线修正镜像与背面手性。透明顶点仅在单次 draw 内由远及近排序（Iris shadow 保原序），未写入预留容量不得暴露旧内存。
- `NativeRenderer.render()` 返回 `boolean`：有效空结果校验通过返 `true`，非空须推进 direct 区间或完成整段 fallback 回放才返 `true`。

**所有权与时序**

#### 并行输出与宿主提交

并行顶点任务写入预分配互不重叠区间，同一几何组不跨任务拆分。宿主输出区间同步借用给单次 Render（扩容、anchor、禁止重入与 fence 见[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)）。

**失败与拒收**

#### 输出与失败

| 失败类型 | 处理与传播 |
|---|---|
| 纯输出拒绝（姿态完整，但区间不足/矩阵非法/输出溢出） | 仅拒本次输出，保留姿态；不推进 direct，不回放 fallback |
| 状态撤销（姿态损坏/顶点数不匹配；混合失败优先） | 撤销发布状态；不推进 direct，不回放 fallback |
| Fallback 回放期间宿主 `VertexConsumer` 抛异常 | 原样向外传播，无回滚 |
| 实体求值期 OOM | 执行负责方收尾，绘制拿不到 Prepared；不包宿主 consumer |

公共错误不默认切输出路径兜底，语义等价见[创作语义优先](../../product-decisions/requirements/req-render-model-consistently.md#ddauthoring-semantics-before-optimization)。

**证据与依赖**

依赖[帧状态发布与借用](#帧状态发布与借用)、[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)与[渲染问题](../../status/known-issues/rendering.md)。

## 设计取舍

- **按完整几何组预分配互不重叠输出区间**：消除多线程 append 竞争，保证顶点顺序确定与容量一次算清；代价是超大几何组可能导致尾部负载不均。
- **共享 scratch/fallback 缓冲与执行器**：降低单帧临时分配；代价是 `Render` 调用侧目前全局串行，未来并发 `Render` 需先拆分共享态。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `NativeBakedModel` | `bake`/`read`/`serialize` 不可变几何与前序骨骼映射 |
| `GeoModelState` / `NativeModelState` | 先撤后发、canonical/mutable 槽与局部根提取 |
| `BonePoseView` | Extract 产出的帧内借用姿态与 locator 视图 |
| `NativeRenderer` / `FallbackVertexWriter` | 路径探测、direct 推进、fallback 完整回放与提交判定 |
| `IGeoRenderer` / `GeoRenderData` | 宿主接管裁决、借用窗口与 hook 后复核 |
| `AnimationParallelTicker` | `renderLevel` 异步求值范围、按需汇合与 `body -> arm` 投影 |

视觉、重入与验证缺口见[渲染问题](../../status/known-issues/rendering.md)。
