# Java 动画、绘制交接与扩展复杂度清单（AN）

核心张力：多实体共享不可变资产下的私有运行态隔离、同帧异步求值与多 pass 共用历史的姿态协调、Molang 动作权限与音频的宿主安全交接，以及可选扩展的加载前隔离。架构全貌见[动画总览](../architecture/animation/overview.md)、[渲染总览](../architecture/rendering/overview.md)与[集成总览](../architecture/integration/overview.md)。

## 实体状态、调度与多 pass 姿态

### AN-01 实体私有求值状态
- **为什么存在**：实体与卡片共享不可变模型和编译模块，但每个 owner 各自持有独立的动画历史、controller、Roaming 数组与骨骼状态；世界玩家安装另按请求持最多四个物理世界并串行复用参数暂存。主线程固定帧输入草稿后交付求值，兼容换肤保历史、显式同值重选建新态；本体交还后配对独立手臂，载具投影在汇合后复核提交。
- **删掉会炸什么**：不同实体间动画进度、随机种子与 Roaming 变量串扰；快照绑单次安装会在卸载或迟到恢复时丢值。
- **可简化条件**：实体隔离属硬义务；宿主输入若天然不可变，可简化 GUI 输入捕获与临时主体作用域桥接。
- **关键入口**：`ClientRoamingSession`、`EntityExpressionRuntime`、`AnimatableEntity`、`AnimationProcessor`、[实体与帧状态](../architecture/animation/entity-lifecycle.md#对象寿命与模型使用)。

### AN-02 异步实体任务的串行与汇合
- **为什么存在**：世界实体与 GUI 卡片求值提交到工作线程并行推进，主线程派发前固定宿主输入与开关代次。世界本体在原任务独占窗口按相位领 Ready 并安装；载具与需座位输入的物理乘客共用队列项，但各自保独立 Future 以允许先画载具（代价是主线程接管时须补派乘客并预先复制原生姿态）。全部读者退出后才提交记账、连接额度、载具投影与共享 lease 释放；GUI 共享单次批次等待后再逐项归还与发布副作用。
- **删掉会炸什么**：求值、提取、绘制与资源关闭并发踩踏同一私有态；允许跨帧还会撞上 Molang/扩展对实时实体与世界的宿主借用和迟到副作用。
- **可简化条件**：实测主线程 inline 求值不破帧预算时，可整套删除异步池、原地领取与帧末 drain（见 [Q-01](#q-01)）。
- **关键入口**：`AnimationParallelTicker`、`VehicleTaskGroup`、`WorldEntityUpdates`、`EntityExecutionLifecycle`、`CatalogPageFrame`、`GuiFrameTasks`、[帧执行](../architecture/rendering/overview.md#状态与绘制并发)。

### AN-03 跳过求值时维持逻辑时间
- **为什么存在**：远处或不可见实体降频求值，owner 维护已接纳的 `tick`/`time` 双基线，恢复时一次消费累计跨度。世界物理沿用主限频、独立展示全频，各来源分记已处理帧与宿主时间；非法输入耗尽当帧机会，暂停复用与半频跳过不推进基线。
- **删掉会炸什么**：固定步长会让降频实体慢放或漏/重触关键帧；观察推进基线会让多 pass 加速或重复触发动作。
- **可简化条件**：取消远距限频可移除跨度补偿，但“重复观察不推时间与不重触动作”不可省（见 [O-07](#o-07-实际求值限频)）。
- **关键入口**：`EntityAnimation`、[动画总览](../architecture/animation/overview.md#时间推进与观察)。

### AN-04 多 pass 共用历史的输出分离与姿态恢复
- **为什么存在**：世界、背包、小人与阴影共用 controller 与工作骨，按来源保留已完成原生姿态供重复借用；重求前先恢复 coded 动画对工作骨的原地改写，背景初始数组独立绑定实际 target 与 `GeoModel`。
- **删掉会炸什么**：单 pass 的头部隐藏或 coded 改写污染后续 pass，或第一人称背景误用动画姿态与旧模型资源。
- **可简化条件**：coded 姿态不再原地改写时可删恢复逻辑；跨独立请求复用仍需保留世界完成姿态。
- **关键入口**：`AnimatableEntity.update`、`EntityAnimation.computePose`、`PlayerPoses`、`EntityRenderOutputs`、`PlayerAnimatableCapability.recoverLastCodedAnimation`、[实体与帧状态](../architecture/animation/entity-lifecycle.md)。

### AN-22 安装初值与世界观察
- **为什么存在**：由[主推进](../architecture/animation/entity-lifecycle.md#世界玩家视觉物理)固定单次安装初值，隔离不同玩家与来源（无初始化声明则直接复用固定资产）。[录制](../architecture/rendering/overview.md#穿戴物理调试叠加)仅在选中安装复制同轮数据，由主线程收回执行权后接纳；停止先撤资格，后台写完前缀。
- **删掉会炸什么**：按世界首次创建取值会让迟开背包提前采用新配置，按共享准备取值会把首名玩家配置串给他人；轮询 HUD 会重收暂停态，依赖正文绘制会漏未绘样本。
- **可简化条件**：仅做即时调试时，可移除播放、骨姿态与写出队列。

## 动作权限、Molang 执行与音频播放

### AN-05 固定入口许可与领域动作
- **为什么存在**：脚本控制器仅在选择窗口内可改播放；物理参数在同轮组件借用求值，退出控制器并关许可后待清理与本地事件完成再提交；远端事件与主推进共享一次安装初始化，防早到写入被覆盖；本地 `sync` 待源轮归还后交付，按累计入队数封顶派生工作。
- **删掉会炸什么**：keyframe 越权改运行态 controller；同步重入源 owner 引发借用冲突与状态损坏或短队列无限派发。
- **可简化条件**：动作去重与 owner 边界不可省；进一步收拢提交点可减少分散的入口门禁。
- **关键入口**：`MolangContext`、`ControllerActionBuiltins`、`CodedAnimationController.process`、`EntityExpressionRuntime`、[Molang 运行契约](../architecture/animation/molang-runtime.md#invocation-与效果)。

### AN-06 模型覆盖、内建动作桥接与解析复用
- **为什么存在**：模型 controller 优先覆盖内建动作，未覆盖回退 coded/默认；运行时缓存名称到动画对象的解析供多 player 复用；GUI 按安装物化共享插值段（各播放器独立游标），随安装一起清理。
- **删掉会炸什么**：丢基础原版动作，或反复触发共享查询/重建插值结构；注意解析缓存当前无容量上限。
- **可简化条件**：实测共享解析开销可忽略时可直接删 `ControllerAnimationCache`；Hybrid 覆盖桥接不可省。
- **关键入口**：`HybridAnimationController`、`ControllerAnimationCache`、[控制器与播放](../architecture/animation/controllers-and-playback.md)、[GUI 插值段](../architecture/animation/controllers-and-playback.md#gui-插值段的生命周期)。

### AN-08 现存并行动画的旋转混合补丁
- **为什么存在**：parallel controller 保留 `blendRotation` 与 cached point accumulation 补丁，用于规避历史过渡混合问题。
- **删掉会炸什么**：改变现存高并行动画作品的骨骼旋转数值结果。
- **可简化条件**：经真实作品核验并确认兼容等级（见 [Q-06](#q-06)）后可直接移除。
- **关键入口**：`AnimationProcessor`、`CodedAnimationController`、[Q-06](#q-06)。

### AN-20 模型声音作者登记、消费驱动播放与 prepared host adapter
- **为什么存在**：同一 entity/controller manager 统一登记 pending 与已提交句柄确保 `stop`/强切生效；默认播放走消费接缝，前缀 PCM 足够时不建 decoder，遇缺口再按需恢复（关联 `MN-25`、`NR-14`），取消先封口待 worker 归还后再清理。
- **删掉会炸什么**：准备期内 `stop` 失效；提前建 decoder 浪费 CPU/内存；误把前缀尾当 EOF 截断声音。
- **可简化条件**：改全量 PCM 或直通流式解码可删缺口恢复与两段交接；统一 owner 与取消封口不可省。
- **关键入口**：`SoundInstanceManager`、`ClientAudioRuntime`、`PlaybackAudioStream`、`CustomSoundInstance`、[音频总览](../architecture/model-management/audio/overview.md#播放终态)。

### AN-21 共同声明与最终类型化计划
- **为什么存在**：builtin 与外部扩展共用声明 schema，一次接纳派生普通/intrinsic 视图并导出依赖与三态效果（`ACTION`/`CONTEXT`/`STABLE`）；启动期按 GUI 根主体类链接宿主成员并只读共享；静态确定值载体、复制规则与 AOT/GUI 双入口，安装时缓存 `SubjectBinding` 并用固定数组分派 hook，执行期仅留顶层 provenance。
- **删掉会炸什么**：多套符号表导致 GUI 与 FULL 语义漂移；缺 `SubjectBinding` 与值复制边界致主体错绑或外部可变态泄漏。
- **可简化条件**：放弃 AOT 仅留解释器，或收窄扩展声明机制，可简化类型化计划与双入口分发。
- **关键入口**：`DeclarationSchema`、`WholeUnitSemanticCompiler`、`StaticValuePlan`、`ExpressionBinding`、[Molang 声明](../architecture/animation/molang-declarations.md)。

## 顶点提交与可选扩展隔离

### AN-11 连续顶点与宿主 consumer 的双路径
- **为什么存在**：连续内存布局的 `VertexConsumer` 走 direct 路径经预留地址 JNI 直写；未知或第三方包装 consumer 走 fallback 经中间数组回放。
- **删掉会炸什么**：删 fallback 丢失包装 consumer；删 direct 退回全量中间拷贝。
- **可简化条件**：实测 fallback 吞吐达标或宿主统一单一连续缓冲时，可收拢为单路径。
- **关键入口**：`NativeRenderer.probeVertexConsumer`、`NativeRenderer.render`、`FallbackVertexWriter`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### AN-12 成功后提交宿主输出
- **为什么存在**：direct 预留、fallback 回放均在 native 成功返回后才提交；提交前复核安装与输出借用（防外部 hook 退休实体），重提取先撤旧版本，事件/维度/开关变更撤后续借用资格而不中断已借用绘制。
- **删掉会炸什么**：native 中途失败的半残顶点污染宿主全局 `BufferBuilder`、手部适配器误消原版手臂，或提交已失效实体输出。
- **可简化条件**：防半残顶点污染宿主属硬底线，不可删除。
- **关键入口**：`NativeRenderer.render`、`VertexBufferAccessor`、`GeoReplacedEntityRenderer`、[绘制借用](../architecture/rendering/overview.md#视觉物理增量与绘制借用)、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### AN-09 生成依赖级兼容 checker
- **为什么存在**：编译期扫描扩展及其外部模组依赖，生成独立 checker/probe/manifest，供运行时在触碰扩展类前验证外部 API 兼容性。
- **删掉会炸什么**：当前 loader 下直接删除会让所有依赖型 handler 与自动 Molang 声明因缺 checker 被跳过。
- **可简化条件**：真实联动样本证实轻量版本门禁或手写探测已够用时（见 [Q-07](#q-07)），可整体移除代码生成管线。
- **关键入口**：`ExtensionCompatibilityProcessor`、`CompatibilityAnalyzer`、`CheckerSourceGenerator`、[扩展加载](../architecture/integration/overview.md#扩展接纳与声明发布)。

### AN-10 先检查再加载及局部失败隔离
- **为什么存在**：可选 handler 与 Molang 扩展通过安全资源、all-of 依赖与冲突校验前不初始化类，链接/构造/注册失败按原 owner 局部隔离；手部适配另设 metadata 门禁与注册回滚。
- **删掉会炸什么**：缺失/不兼容联动提前触类加载抛 `NoClassDefFoundError`/`LinkageError`，阻断启动或破坏渲染。
- **可简化条件**：加载前隔离与局部降级属硬义务，反射协议可随 `AN-09` 简化。
- **关键入口**：`CompatibilityQualification`、`MolangExtensions.Collector.freeze`、`ExtensionEventHandlerLoader.registerOne`、`SWarfareCompat`、[集成总览](../architecture/integration/overview.md)。

### AN-23 世界特效跨手部交接
- **为什么存在**　[世界动画采样](../architecture/animation/overview.md#世界特效采样)可在无正文时交付镜头参数。几何须在正文借用期内复制，回调返回后才确认接管。[采样与提交](../architecture/animation/entity-lifecycle.md#世界特效交接)间允许轮后骨覆盖与兼容换肤，样本随会话存，撤销按安装记。A 以原授权和当前资格锁定两段名额，仅让 B 所需参数、掩码和借用跨手部。B 复核安装、[联机授权](../architecture/model-management/sessions/overview.md#新使用资格)与主目标，逐项扣除失效者，外层兜底释放。
- **删掉会炸什么**　合并采样与几何回调会丢第一人称镜头，延迟复制会读到已归还姿态。仅靠帧号会混用[嵌套和全景调用](../architecture/client-frame.md#世界特效窗口)。[静态资源](../architecture/rendering/overview.md#特效设备服务)随目标保留，借用只保证对象活到末读。把任一持有关系当作绘制许可都会在撤权后复用旧样本，反过来让视图撤权释放目标持有的资源又会影响其他视图。
- **实例和批次**　同一声明可有多个脉冲，普通面与壳也可分批。若先摊平成绘制序列，A 无法从相邻批次判断[哪两批必须一起降级](../architecture/rendering/effects-pipeline.md#入口选择)。保留实例边界到选路完成即可，无需在两段之间保留几何。
- **可简化条件**　若宿主保证深度与最终手部颜色同时可用且中间无资格变化，可合并 A/B 窗口。

## 待确认问题

### Q-01
**Native 单次 draw 的 CPU fork-join 仍待裁决，Java 世界渲染窗汇合已获允许但帧尾成本待实测。** `AnimationParallelTicker.renderWorld` 在当次世界渲染内汇合输入已就绪实体任务（含同次玩家物理），Pending 资源与跨帧生产延后。[主循环优先级](../product-decisions/decisions/workload-budget.md#bcno-main-loop-starvation) · [客户端帧交接](../architecture/client-frame.md)

Native `renderer::Render` 需明确允许的线程、工作量与降级边界，并对比 inline 与并行一致性及低核耗时。[NR-09](native-capabilities.md#nr-09-worker-依赖与完成协议)

### Q-06
**并行动画旋转混合补丁（`AN-08`）兼容等级缺作品依据。** 需基于高并行过渡真实作品对比移除 `blendRotation` 前后的数值与视觉差异，决定等价保留或清理。

### Q-07
**依赖级生成 checker（`AN-09`）长期 ROI 缺实证。** 需基于真实外部扩展及 API 破坏变更样本，对比生成 checker 与轻量门禁的误拒率、漏检率与维护成本。

### O-07 实际求值限频
`AN-03` 远距降频需补实机验证，确认整体调度表现及[指令区间推进](../architecture/animation/controllers-and-playback.md#指令区间推进)与循环跨界不漏、不回退、不重触。
