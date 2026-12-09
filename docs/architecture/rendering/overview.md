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
- `AnimationParallelTicker.renderWorld` 在 `renderLevel` 入口开启范围（每负责方至多登记一次），绘制按需单实体 `Future.get` 或渲染线程直跑未领任务，出口 `finally` 汇合剩余任务并交付 `body -> arm` 投影（遇中断先 `get` 再恢复）。GUI 模型列表固定 `GuiFrameInput` 并授予专属单次许可，全 `join` 后主线程发布与注册纹理。共享事实读写窗口须等全部世界与 GUI 读者交接完毕才重开写入（见[共享事实读写窗口](../integration/overview.md#共享事实读写窗口)）。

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

每次绘制刷新矩阵/光照/相机，`RenderContext` 决定槽位与复用（仅本地玩家第一人称主世界身体可让渡外部第一人称动画；Iris shadow 均按阴影路径）：

| 路径 | 槽位与执行 |
|---|---|
| 合格 / 未预调度 level 实体 | Canonical immutable 槽（预调度走动画 worker，未预调度同步） |
| inventory / paperDoll / firstPersonMod / 本地玩家独立或第一人称 irisShadow | Mutable 槽，同步求值，不覆盖 canonical |
| GUI 预览 / 独立 hand | GUI 同帧复用（列表走专属许可）；hand 沿 level immutable 局部提取，背景不推进 |

Canonical 复用仅在完整发布后记录，新帧/mutable 求值/不兼容请求即撤销；恢复输出不重放已提交动作。

#### 视觉物理增量与绘制借用

世界玩家的 Extract 在只读动画属性上合成 `BonePhysicsDelta`。`ysm-gfx` 只接收骨序及骨局部平移和旋转数组，求解器、角色世界和物理资产由实体会话持有。阴影与正文共享已完成增量的身份，预览和第一人称走纯动画提取。

`GeoRenderData` 记录提取时使用的样本身份。每次绘制新借用时核对当前安装和物理样本。包事件在绘制回调内撤销样本后，当前绘制仍由宿主的取消、接管与安装有效性检查收尾。随后发起的正文或阴影根据当前样本重新决定 Extract 的骨输入。纹理卡发布仍以本体绘制成功或模型 hook 接管为准。[世界玩家视觉物理](../animation/entity-lifecycle.md#世界玩家视觉物理)

#### 穿戴物理调试叠加

`/ysmclient physics debug [<target>]` 在本客户端选择一名世界玩家。缺省或 `@s` 选择自己，也可用玩家名、UUID 或实体 ID 寻址。引号内按玩家名匹配，可选中名为 `off` 的玩家。`debug off` 停止采样与叠加。F3+B 独立控制玩法碰撞箱。

线框从有效的世界第三人称正文借用读取完成的模型空间快照，复用本次模型根变换与显示缩放，随宿主线框批次提交。纹理卡、GUI、阴影和独立第一人称跳过线框。HUD 按同一选择与安装读取完成值，显示本步接触是否已采样。体对的静态碰撞许可来自资产定义，接触状态来自最近有采样的成功主步。

在 `/ysmclient physics` 下用 `select node <id>`、`select pair <a> <b>` 或 `select constraint <id>` 选中并高亮条目。参数接受从 0 开始的索引和名称，支持 Tab 补全。数字名称可加引号，重名时用索引定位。用 `layers all|bodies|joints|limits|contacts` 切换线框，`page next|prev|<n>` 翻阅 HUD。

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
