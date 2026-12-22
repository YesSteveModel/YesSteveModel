# 渲染设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

正文管线将已验证几何与骨骼姿态转为 Minecraft 顶点：Java 选纹理、状态与宿主路径，native 做烘焙、提取与顶点计算，Minecraft/Iris 提交缓冲。世界特效用独立几何与帧输入，在手部前后由渲染线程直提 GL 绘制。

## Seam Contract

- 几何、帧状态或 locator：[帧状态发布与借用](#帧状态发布与借用)。
- 顶点交宿主与接管裁决：[顶点输出与宿主接管](#顶点输出与宿主接管)。
- 目标判定、状态保护与程序：[特效设备服务](#特效设备服务)。
- 路由、回写次序与复用：[世界特效的两段绘制](effects-pipeline.md)。

### 共同规则

适用范围：帧状态发布与借用、顶点输出与宿主接管。

#### 本地呈现边界

本机显隐见[本地呈现决策](../../product-decisions/requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)。body 生产与绘制许可分离：屏蔽自身时 body 续推动画、FP 手臂停，恢复按 body 安装重配对。[一致渲染需求](../../product-decisions/requirements/req-render-model-consistently.md#reqrender-model-consistently)要求受支持路径视觉等价，`BakedModel`/schedule/cache 非公开格式；Renderer 仅经 lease 保活资源。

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
| Bake | 几何、基础纹理 alpha、UV、选项 | 不可变几何与前序骨映射；不传纹理，不算动画 |
| Extract | 烘焙几何与 `BoneAttribute` | 帧状态、借用 view、locator、调度；不生顶点 |
| Render | 帧状态、矩阵光照、布局、输出区间 | 成功交宿主 consumer；不改动画，不提交 draw |

#### 几何烘焙、分区与缓存归属

Model Schema、`BakedModel`（只读）与 Serialized cache（依 SIMD/ABI 可删）独立；Renderer 仅向[模型存储](../model-management/storage/derived-artifacts.md)提供 bake profile，校验或 SIMD 不匹配直接拒绝不迁移。前序骨遍历约束层级，每 `CubeGroup` 归单骨与单逻辑分区：普通省全透面，二值透明归透明；强制透明保全部非静态隐藏面（防占位图裁动态皮肤）。[特效几何](../native-runtime/overview.md#特效几何与掩码)独立不参正文分区；`cutout` 表不透明。

| 逻辑分区 | 语义 |
|---|---|
| `cutout` / `cutout_no_culling` | 不透明：背面剔除 / 双面 |
| `translucent` / `translucent_culling` | 透明：双面 / 烘焙绕序反向完整 cube |

#### 状态与绘制并发

- 同 `ModelState` 的 Extract/Render/resize/释放串行；不同实体动画与 Extract 并行。
- `NativeRenderer` 共享 `ParallelExecutor`/scratch/fallback，故 `Render` 调用侧全局串行。
- 世界按需取回单实体，GUI 列表整批退出后发布并注册纹理；见[执行权如何归还](../client-frame.md#执行权如何归还)。

### 帧状态发布与借用

**前置条件与输入**

帧结果仅在原负责方、原安装、对应槽与兼容 `RenderContext` 下有效；替换、撤销或 hook 改许可须重验。

**结果与保证**

Extract 通过后交付帧状态、借用 view、locator 与调度。前序遇非有限或零缩放跳子树；隐藏当前影响本骨与 locator，隐藏子级留本骨跳后代；颜色/透明/glow 不继承，非法 packed 失败。

星芒可绑定无几何、无 locator 的空骨。世界槽 Extract 借用当前安装的[前序骨索引](../../abi/current.md#几何派生物身份)，按本次实际到达且可见的骨发布位集。槽位不从姿态矩阵推断可见性，跳过的子树可能仍留有上次矩阵。共享阴影先求姿时也生成该位集。正文成功交给宿主后，在借用内将支点和偏移按最终姿态与本次根矩阵变换，连同有效 Alpha 脱离到[世界调用](effects-pipeline.md#入口选择)。复用动画样本不复用上次投影。

#### 几何与可见面

Cube 完整性按原始六面判（三轴同正/同负，零厚度不剔除；一/二轴镜像与内向外观察不保证）：

| 几何条件 | 可见面规则 |
|---|---|
| 完整全不透明正尺寸块 | 背面剔除 |
| 完整负尺寸块（含三轴镜像） | 正面剔除（保描边外壳），不因透明改变 |
| 不完整块或透明正尺寸块 | 保留可见背面 |

#### 局部根提取与第一人称配对

`extractSubtree()` 忽略根外祖先/隐藏/无效属性。FP 按 target 与 `GeoModel` 维护 `LeftArm`/`RightArm`/`Background` 三槽（左右手共享纯动画、缺侧根仅影响该侧；背景读初值；`PreparedPart` 不保活）。本体回主线程与 client tick 对齐手臂，新手臂按 FULL 取独立 Ready lease（旧本体合法但拒新 lease 时本体续绘、手部交宿主）。仅本地 FP 主世界身体可让渡外部 FP 动画。

| 路径 | 槽位与执行 |
|---|---|
| 世界正文、共享小人/阴影 | 共世界完成输出（帧首或首同步生成），独立展示不使其失效 |
| 背包 / 独立小人 / 本地 FP 独立阴影 | 独立槽同步生成；背包按摆姿重求（同帧复用物理增量），余同帧复用 |
| 其他 level 实体 / firstPersonMod | 前者 immutable 调度，后者 mutable 纯动画 |
| GUI 预览 / 独立 hand | GUI 同帧复用（列表专属许可），hand 局部提取，背景不推进 |

共享仅复用骨与定位，绘制参数取各自 pass；独立展示改工作骨后，后续重提世界先恢复姿态（不重放动作）。

#### 载具座位与物理根

载具按 `PassengerLocator`/`PassengerLocator2`…（无前导零十进制）绑座，骨序/缺号/隐藏不移位，定位骨缺席保宿主骑乘位禁读残留矩阵；几何与座位共单位缩放模型空间。物理根取双精度世界位与刚性正交朝向，非均匀缩放/剪切/镜像留绘制矩阵，显示缩放仅作用于模型与线框。

#### 视觉物理增量与绘制借用

世界玩家 Extract 在只读动画属性上合成 `BonePhysicsDelta`（`ysm-gfx` 仅收骨序与局部平移/旋转，求解器与资产归实体会话）；预览与独立 FP 纯动画。根变换暂存取前移出防宿主回调重入，异常即弃。`GeoRenderData` 核样本身份（安装/帧号/来源版本/原生状态/物理样本）；重提先撤旧版，兼容纹理重绑清全槽；回调撤样本后按宿主取消/接管/有效性收尾，纹理卡发布以本体成功或 hook 接管为准（见[世界玩家视觉物理](../animation/entity-lifecycle.md#世界玩家视觉物理)）。

#### 穿戴物理调试叠加

本客户端至多选一名世界玩家调试/录制（独立于 F3+B）。仅世界第三人称正文借用样本与选中安装主样本一致时绘线框，HUD 同源、独立展示不补读；缺样本仅显静态拓扑与碰撞许可（求解故障释放世界后持续报缺至改选/退役）。展示依[完成快照](../native-runtime/overview.md#视觉物理资产与实体世界)（停用仅预览；暂停改选或复位接触未采样）。录制受他目标与[未结束写出](../runtime/overview.md#穿戴录制写出)阻塞，字段见[视觉物理录制与离线诊断](../../snapshot-release-notes/physics-recording.md)。`PhysicsDebugController.observe` 主线程等任务并验世界槽后投只读定义表：未调试不读快照；仅调试留快照与接触；已登记观察覆写前另存阻尼前重力倍率、[当轮播放](../animation/controllers-and-playback.md#播放状态)、coded 骨姿、写回增量、根朝向与双精度差分位移，于[执行权归还](../client-frame.md#执行权如何归还)核身份/维度/传送/启用期交回脱离值（安装或世界槽故障终结，独立槽不影响；主动停先撤资格再等任务）。

**所有权与时序**

#### 资源与状态

`BakedModel` 跨实体共享，`ModelState` 保活 backing 并独占姿态与调度。`BonePoseView`/locator 为纯借用，下次 Extract/`invalidate`/`close` 前须停消费（Java 可达不延 native 地址寿命）。`GeoRenderData` 在 `consumePrepared` 窗借用并 hook 后复核；reset/retire 即撤资格，退借用后物理释放。

**失败与拒收**

**先撤后发**：`GeoModelState.extract()` 先撤 Java 资格，JNI 先清 native valid；全流程过才发布，任步败不可消费。成功 draw 或纯输出拒收不撤姿态，状态损坏则撤。

**证据与依赖**

依赖[实体执行权](../animation/entity-lifecycle.md#执行权与任务交接)、[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)。

### 顶点输出与宿主接管

**前置条件与输入**

帧状态须有效。三正交维度：Java `RenderType`（宿主状态与 consumer）、native context（绘制环境，Iris shadow 属环境）、`VertexKind`（顶点布局）。

**结果与保证**

接管依当次本体：玩家缺输出跳帧防闪现；载具/投射物失败交宿主一次（鱼漂零俯仰，退休跳过并告警）；FP 左右手成功（含合法空）取消宿主手臂，缺根保留；hook 后复核，退休实体退出借用后释放。

#### RenderType、context 与 VertexKind

| 路径 | 选择与交接 |
|---|---|
| Vanilla / Iris direct | 暴露 `VertexBufferAccessor` 且匹配 `NEW_ENTITY`/Iris 布局；成功推区间 |
| Fallback（`FallbackVertexWriter`） | 无 accessor 或未知布局；成功完整回放至原 `VertexConsumer` |

RGB 为 `round(parent * bone / 255)`，不透明留上层 alpha、透明乘骨 alpha；glow `-1` 沿上层、`0–15` 覆双光照；双面背面反法线、非保角重归一、PBR 切线修镜像与背面手性。透明顶点单次 draw 由远及近排序（Iris shadow 保序），禁曝未写内存。`NativeRenderer.render()` 合法空返 `true`，非空须推 direct 或回放 fallback。

**所有权与时序**

#### 并行输出与宿主提交

并行顶点写预分配互不重叠区间，单几何组不拆；宿主区间同步借单次 Render（见[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)）。

**失败与拒收**

#### 输出与失败

| 失败类型 | 处理与传播 |
|---|---|
| 纯输出拒收（区间不足/矩阵非法/溢出） | 拒本次保姿态；不推 direct、不回放 fallback |
| 状态撤销（姿态损坏/顶点数错配；混合优先） | 撤发布态；不推 direct、不回放 fallback |
| Fallback `VertexConsumer` 异常 | 原样传播无回滚 |
| 求值期 OOM | 负责方收尾，无 Prepared；不包宿主 consumer |

公共错误不默认切路径兜底（见[创作语义优先](../../product-decisions/requirements/req-render-model-consistently.md#ddauthoring-semantics-before-optimization)）。

**证据与依赖**

依赖[帧状态发布与借用](#帧状态发布与借用)、[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)、[渲染问题](../../status/known-issues/rendering.md)。

### 特效设备服务

[渲染资源归属](../../development/client-frame.md#按使用者划分渲染资源)区分安装私有态、目标依赖与设备共享存储。FULL 等待内建程序就绪，固定内建变体的寿命由设备统一管理。作者程序即使通过同一入口复用，仍随相关目标及其在途使用回收。`ClientRenderContext` 持有唯一的 `EffectsDevice`，停服先封接纳，再退查询、在途工作和存活结果。迟还的帧借用只保留原对象的[清理权](effects-gl-state.md#设备与附件)。

**前置条件与输入**

每个 [FULL 候选](../model-management/client-resources/overview.md#特效图像)用已准入计划和所选皮肤建立清单。按声明、遍序和实际输出列出可达程序，包括双路关光、加权回退和独立回写。骨骼发光和玩家镜头可由动画单独驱动，即使没有自定义声明也列入。固定设备能力可排除不支持的程序。当前开关、可见性、脉冲、本机名额和主目标挂接均留给[视图选择](effects-pipeline.md#入口选择)。

**结果与保证**

同代自定义程序按物理变体摘要共享，必需默认目标与普通目标分开。内建程序按变体共享。最后一个目标退出后，保留已链接结果和确定的编译、链接或接口错误，直到重载、换上下文或关闭。下次申请直接结算，失败由新容器报告。未收取的工作即使后台已完成也要取消，临时分配失败不跨空档保留。链接后重设活跃块、采样单元与 uniform。UBO 覆盖逻辑长与驱动最小容量并对齐，`vec3` 后标量复用第四分量前核偏移。基础图是否必需由实际链接留下的采样器决定。

图像同样区分必需默认目标与普通目标。同一容器内相同内容、格式和尺寸的图像可共享解码，颜色与数据各持独立表示，采样方式随绑定。共享结果不转让[区域源码](../model-management/storage/derived-artifacts.md#特效阶段源码)读写权。首次发布后断开来源，换代可独立重建。

**所有权与时序**

[启动批次](../runtime/overview.md#客户端资源调度)与[外帧入口](../client-frame.md#世界特效窗口)沿同一流程推进。目标登记时一次持有整份去重清单。排队只控制推进，轮到该目标前即使前一持有者退出，也不会丢失在途工作和已有结论。共享程序仍按声明记录诊断与首次使用。程序和图像共用后台容量与渲染线程墙钟额度。

| 竞争 | 保留与让出 |
|---|---|
| 等待队列 | 每轮每目标尝试入队一项，共享工作只入队一次。新工作满队时保留队首候选及其清单位置，后来者排尾 |
| 后台任务与字节 | 按序预留读取、组装或解码峰值，超限单项可独占空池。阶段源码交驱动、像素无待传表示或取消的执行者实际退出后归还相应占用 |
| 驱动工作 | 程序启动、轮询、完成绑定和整图上传逐笔计时，两类均可提交时轮换先手。慢读不占在途链接位置，无并行扩展每批最多新启一个程序 |
| 图像上传 | 尝试即计次数和字节，队首已就绪图像放不下时留至下一批。超限大图可独占尚未上传的批次 |

全部依赖都有结论后，在 [GL 守卫](effects-gl-state.md#宿主状态)外通知候选继续。首次发布仍要完成正文准备与宿主注册。已发布目标换代时正文可继续绘制，整份新结果齐备后才恢复特效资格。设备登记候选和存活目标的清单，清单不反向持有目标。闲置、落选、切换加权路径和挂接失败均保留静态引用。

取消、目标清理或换代归还对应引用。视图另借实际使用的对象直至末次消费，旧代借用只保活，不授权继续绘制。确认原上下文销毁且对象已随之释放后才只清记录。暂时切走不能证明原对象已经消失。

**失败与拒收**

容量不足和执行器暂拒保留进度。驱动拒绝或图像准备失败是对应依赖的确定结论，仅跳过依赖它的绘制。诊断按声明还原阶段、路径和可信行号。单次驱动调用可超过软限额，返回后停止本批后续可推迟提交。

## 设计取舍

- **按 FULL 目标准备**　把静态资源成本移到加载和换代，首次发布可能延后，闲置目标仍占显存。短脉冲与多视图换路无需重新排队。
- **整几何组预分配互不重叠区间**：消 append 竞争并确定序与容量；代价是超大组可能尾负载不均。
- **共享 scratch/fallback 与执行器**：降分配；代价是 `Render` 串行。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `NativeBakedModel` / `GeoModelState` / `NativeModelState` | 烘焙、先撤后发、槽位与局部根 |
| `BonePoseView` / `NativeRenderer` / `FallbackVertexWriter` | 借用视图、路径探测与顶点输出 |
| `IGeoRenderer` / `GeoRenderData` / `AnimationParallelTicker` | 接管、样本核对、异步求值与手臂投影 |
| `EffectResources` / `EffectPreparation` | FULL 清单、代际结果与共享预算 |
| `EffectsDevice` / `GlEffectsRenderer` | 入口选取、特效提交与[目标寿命](effects-pipeline.md#目标寿命) |

缺口见[渲染问题](../../status/known-issues/rendering.md)。
