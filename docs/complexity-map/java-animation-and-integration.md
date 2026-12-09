# Java 动画、绘制交接与扩展复杂度清单（AN）

本域的复杂度主要来自四个边界：多实体共享不可变资产但严格隔离运行状态、同帧异步求值与多 pass 共用动画历史之间的姿态协调、Molang 动作权限与音频播放的宿主安全交接，以及可选模组扩展的加载前隔离。架构全貌见[动画总览](../architecture/animation/overview.md)、[渲染总览](../architecture/rendering/overview.md)与[集成总览](../architecture/integration/overview.md)。

## 实体状态、调度与多 pass 姿态

### AN-01 实体私有求值状态
- **为什么存在**：多个实体与 GUI 卡片共享不可变模型与编译模块，但每个 owner 必须独占动画历史、controller、physics、Roaming 数组与骨骼状态；主线程先固定帧输入草稿再交任务求值，临时主体值退出前恢复，兼容纹理切换保留历史而显式同值重选重建状态；本体交还后可配对独立手臂，载具投影在帧汇合后复核乘客与实际安装再提交。
- **删掉会炸什么**：合并可变状态会导致不同实体间动画进度、随机种子和 Roaming 变量串扰；把恢复快照绑在单次安装上会在卸载或迟到恢复时丢值。
- **可简化条件**：实体隔离是产品硬义务，不可删除；若宿主输入本身不可变，可简化 GUI 帧输入捕获与临时主体作用域桥接。
- **关键入口**：`ClientRoamingSession`、`EntityExpressionRuntime`、`AnimatableEntity`、`AnimationProcessor`、[实体与帧状态](../architecture/animation/entity-lifecycle.md#对象寿命与模型使用)。

### AN-02 异步实体任务的串行与汇合
- **为什么存在**：世界实体与 GUI 卡片的求值提交到工作线程并行推进。世界本体由帧号、首检与固定相位控制 Ready 领取，有候选时在原任务的独占窗口安装。载具先提交，让乘客取本帧姿态时只归还对应任务，代价是靠前乘客可能推迟后续实体提交。渲染和乘客取样可通过队列 `remove` 原地执行尚未领取的任务，仍由原 `get` 归还执行权并完成本实体回放。全部读者退出后才提交需求记账、连接额度、载具投影与共享 lease 释放。GUI 页面先提交后台卡片再执行首卡，汇合全部已接纳任务后发布结果与帧副作用。
- **删掉会炸什么**：私有求值、提取、绘制与资源关闭会并发访问同一状态。即使为绘制单独保留一份输出，Molang 和扩展组件仍会借用实时实体、世界及第三方 provider。允许任务跨帧还需要处理这些宿主借用和迟到副作用。
- **可简化条件**：若实测证明主线程 inline 求值在典型实体数下不突破帧预算，可彻底删除异步任务池、原地领取、执行许可与帧末 drain（另见 [Q-01](#q-01)）。
- **关键入口**：`AnimationParallelTicker`、`EntityExecutionLifecycle`、`CatalogPageFrame`、`GuiFrameTasks`、[帧执行](../architecture/rendering/overview.md#状态与绘制并发)。

### AN-03 跳过求值时维持逻辑时间
- **为什么存在**：远处或不可见实体会按距离与可见性降低求值频率，因此每个 owner 维护已接纳的 `tick` 与 `time` 双基线，恢复求值时一次性消费累计时间跨度。世界本体的物理沿用主求值的限频结果，独立保留上次合法物理样本的宿主时间，以便应用传送和非法输入恢复时的复位规则。
- **删掉会炸什么**：若每次执行按固定步长推进，被降频实体会动作变慢或漏/重触发关键帧动作；若观察也推进基线，多 pass 渲染会加速或重复触发动作。
- **可简化条件**：若取消远距求值限频，可移除累计跨度补偿，但“重复观察不推进时间与不重复触发动作”仍需保留（见 [O-07](#o-07-实际求值限频)）。
- **关键入口**：`AnimatableEntity`、[动画总览](../architecture/animation/overview.md#时间推进与观察)。

### AN-04 多 pass 共用历史的输出分离与姿态恢复
- **为什么存在**：世界主 pass、阴影 pass、物品栏与第一人称（双手与背景）共用实体的 controller 历史，因此需要区分 canonical 输出与按需重求值槽位，并在进入后续 pass 前恢复 coded 动画对骨骼的破坏性姿态修改；背景初始数组独立绑定到实际 target 与 `GeoModel`。
- **删掉会炸什么**：某个 pass 的头部隐藏或 coded 姿态修改会污染后续 pass，或让第一人称背景误用动画姿态与旧模型资源。
- **可简化条件**：若把可变 draw 参数与可复用骨骼姿态彻底拆开、不再在共享输入上原地改写，可大幅缩减跨 pass 姿态恢复逻辑。
- **关键入口**：`AnimatableEntity.update`、`AnimatableEntity.computePose`、`PlayerAnimatableCapability.recoverLastCodedAnimation`、[实体与帧状态](../architecture/animation/entity-lifecycle.md)。

## 动作权限、Molang 执行与音频播放

### AN-05 固定入口许可与领域动作
- **为什么存在**：表达式执行在不同入口拥有不同副作用权限（如 coded controller 仅允许在 `process` 选择窗口内修改）；本地 `sync` 延迟到当前借用正常结束后恰好交付一次，避免同步重入源 owner；消费远端 `sync` 时先执行本次 `sync` 的 handler 再采用下一段状态；遇到普通异常立刻清空未交付载荷。
- **删掉会炸什么**：keyframe 越权篡改正在运行的 controller 状态；同步重入源 owner 导致借用冲突与状态损坏。
- **可简化条件**：动作去重与 owner 边界不可省；若进一步收拢动作提交点，可减少分散在各入口的窗口门禁。
- **关键入口**：`MolangContext`、`ControllerActionBuiltins`、`CodedAnimationController.process`、`EntityExpressionRuntime`、[Molang 运行契约](../architecture/animation/molang-runtime.md#invocation-与效果)。

### AN-06 模型覆盖、内建动作桥接与解析复用
- **为什么存在**：模型声明的 controller 优先覆盖内建动作，未覆盖行为回退到 coded 或默认实现；运行时 controller 缓存名称到动画对象的解析结果供多个 player 复用；GUI 另按实体安装物化并保留命中插值段（同安装播放器共享段但分别推进游标），与解析缓存共用安装清理。
- **删掉会炸什么**：去掉桥接会丢失基础原版动作；去掉解析缓存或 GUI 实体段复用会反复触发共享查询或重建插值结构（若改为共享整条已绑定片段会把首次读取成本推回整条轨道）；解析缓存当前无容量上限，随查询名数增长。
- **可简化条件**：若实测共享解析开销可忽略，可直接删除 `ControllerAnimationCache` 以消除失效责任与无界键增长；Hybrid 覆盖桥接不可省。
- **关键入口**：`HybridAnimationController`、`ControllerAnimationCache`、[控制器与播放](../architecture/animation/controllers-and-playback.md)、[GUI 插值段](../architecture/animation/controllers-and-playback.md#gui-插值段的生命周期)。

### AN-08 现存并行动画的旋转混合补丁
- **为什么存在**：parallel controller 仍保留 `blendRotation` 与 cached point accumulation 补丁，源码注释指向规避历史过渡混合问题。
- **删掉会炸什么**：会改变现存使用高并行动画作品的骨骼旋转数值结果。
- **可简化条件**：经真实并行动画作品核验并明确兼容等级（见 [Q-06](#q-06)）后，若确认原问题已修复或允许微调，可直接移除该补丁。
- **关键入口**：`AnimationProcessor`、`CodedAnimationController`、[Q-06](#q-06)。

### AN-20 模型声音作者登记、消费驱动播放与 prepared host adapter
- **为什么存在**：声音事件在同一 entity/controller manager 中统一管理 pending 与已提交句柄以保证 `stop`/强切生效；默认播放走统一消费接缝，前缀 PCM 缓存足够时不创建 decoder，出现缺口才按需恢复（关联 `MN-25`、`NR-14`），取消时先封口再等 worker 归还借用后清理。
- **删掉会炸什么**：拆裂 pending 与播放 owner 会让准备窗口内的 `stop` 失效；提前恢复 decoder 会浪费 CPU/内存；误把前缀末尾当 EOF 会截断声音。
- **可简化条件**：若放弃前缀缓存与按需恢复（改为一次性完整 PCM 或直通流式解码），可移除消费缺口恢复与两段交接逻辑；统一 owner 与取消封口仍需保留。
- **关键入口**：`SoundInstanceManager`、`ClientAudioRuntime`、`PlaybackAudioStream`、`CustomSoundInstance`、[音频总览](../architecture/model-management/audio/overview.md#播放终态)。

### AN-21 共同声明与最终类型化计划
- **为什么存在**：builtin 与外部扩展共用同一声明 schema，一次接纳派生普通与 intrinsic 视图，完整依赖与三态效果（`ACTION`/`CONTEXT`/`STABLE`）直接从元数据导出；客户端启动按实际 GUI 根主体类链接宿主成员，普通卡、纹理卡与预览生成只读借用同一张表，调用点按供参数量筛选后的分派计划归各表达式；静态确定值载体、复制规则与 AOT/GUI 入口，安装时缓存 `SubjectBinding` 并用固定数组分发 holder hook；执行期仅保留顶层 provenance 与原始异常，不建影子栈。
- **删掉会炸什么**：拆成多套符号表会造成 GUI 解释与 FULL AOT 语义漂移；缺少 `SubjectBinding` 与值复制边界会导致主体错绑或外部可变状态泄漏。
- **可简化条件**：若放弃 AOT 静态编译只保留解释器，或大幅收窄 Molang 扩展声明机制，可简化类型化载体计划与双入口分发。
- **关键入口**：`DeclarationSchema`、`WholeUnitSemanticCompiler`、`StaticValuePlan`、`ExpressionBinding`、[Molang 声明](../architecture/animation/molang-declarations.md)。

## 顶点提交与可选扩展隔离

### AN-11 连续顶点与宿主 consumer 的双路径
- **为什么存在**：可识别连续内存布局的宿主 `VertexConsumer` 走 direct 路径，经预留地址和 anchor 由 JNI 原地直写；其他未知或被其他模组包装的 consumer 走 fallback 路径，先写中间数组再回放。
- **删掉会炸什么**：删掉 fallback 会直接丢失未知包装 consumer（含部分第三方模组渲染器）；删掉 direct 会退回全量中间数组拷贝。
- **可简化条件**：若实测 fallback 路径吞吐已满足目标，或宿主渲染管线统一为单一连续顶点缓冲，可收拢为单输出路径。
- **关键入口**：`NativeRenderer.probeVertexConsumer`、`NativeRenderer.render`、`FallbackVertexWriter`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### AN-12 成功后提交宿主输出
- **为什么存在**：direct 路径先预留，native 成功返回后才推进写指针。fallback 路径也在成功后回放顶点。外部 hook 可退休实体，提交几何前须复核安装与输出借用。包事件可撤销玩家物理样本的后续借用资格，已借用的绘制按原检查点完成。
- **删掉会炸什么**：native 中途失败时已写入的半残顶点会污染宿主全局 `BufferBuilder` 与后续世界渲染，或让第一人称手部适配器错误取消原版手臂绘制，亦或在外部 hook 退休实体后误提交已失效输出。
- **可简化条件**：防止半残顶点污染宿主场景属于硬底线，不可删除。
- **关键入口**：`NativeRenderer.render`、`VertexBufferAccessor`、`GeoReplacedEntityRenderer`、[绘制借用](../architecture/rendering/overview.md#视觉物理增量与绘制借用)、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### AN-09 生成依赖级兼容 checker
- **为什么存在**：编译期扫描扩展代码及其外部模组依赖，生成独立 checker、probe 与 manifest，供运行时在触碰扩展类之前检查目标环境中外部 API 是否兼容。
- **删掉会炸什么**：在当前 loader 架构下，直接删除生成端会导致运行时因找不到 checker 而跳过所有依赖型 handler 与自动 Molang 声明。
- **可简化条件**：若真实联动样本表明更窄的版本范围检查或手写显式探测接口已足够（见 [Q-07](#q-07)），可移除整套编译期分析与代码生成管线。
- **关键入口**：`ExtensionCompatibilityProcessor`、`CompatibilityAnalyzer`、`CheckerSourceGenerator`、[扩展加载](../architecture/integration/overview.md#扩展接纳与声明发布)。

### AN-10 先检查再加载及局部失败隔离
- **为什么存在**：任何可选扩展 handler 与 Molang 扩展在通过安全资源、all-of 依赖与冲突校验前绝不初始化类，链接/构造/注册失败全部按原 owner 局部隔离；内部手部适配使用独立 metadata 门禁与注册回滚。
- **删掉会炸什么**：缺失或不兼容的可选联动模组会提前触发类加载并抛 `NoClassDefFoundError`/`LinkageError`，直接阻断游戏启动或破坏主渲染。
- **可简化条件**：加载前隔离与局部降级属于产品硬义务，不可删除（但具体反射协议可随 `AN-09` 简化）。
- **关键入口**：`CompatibilityQualification`、`MolangExtensions.Collector.freeze`、`ExtensionEventHandlerLoader.registerOne`、`SWarfareCompat`、[集成总览](../architecture/integration/overview.md)。

## 待确认问题

### Q-01
**Native 单次 draw 的 CPU fork-join 仍待裁决，Java 世界渲染窗汇合已获允许但帧尾成本待实测。** `AnimationParallelTicker.renderWorld` 在当次世界渲染内汇合输入已就绪、可独立完成的实体私有安装与动画任务。玩家物理属于同一次本体更新，计入等量工作的帧尾实测。Pending 资源、网络输入与跨帧生产留待后续更新。[主循环优先级](../product-decisions/decisions/workload-budget.md#bcno-main-loop-starvation) · [客户端帧交接](../architecture/views/client-frame-seams.md)

Native `renderer::Render` 的顶点输出 fork-join 仍需确定允许的线程、工作量与降级边界，并以同一负载核对 inline 与并行输出的一致性及低核设备耗时。[NR-09](native-capabilities.md#nr-09-worker-依赖与完成协议)

### Q-06
**并行动画旋转混合补丁（`AN-08`）的兼容等级缺少作品依据。** 需收集依赖高并行过渡动画的真实作品样本，对比移除 `blendRotation` 前后的数值与视觉差异，再决定是作为稳定特性等价保留还是直接清理。

### Q-07
**依赖级生成 checker（`AN-09`）的长期 ROI 缺少对比依据。** 需基于真实外部扩展及 API 破坏性变更样本，对比编译期生成 checker 与轻量版本/接口门禁的误拒率、漏检率与维护成本，决定是否收窄检查面。

### O-07 实际求值限频
`AN-03` 允许远处实体降频求值，但仍需补齐实机验证，确认实际调度下的整体表现及[指令区间推进](../architecture/animation/controllers-and-playback.md#指令区间推进)与循环跨界的执行顺序正确，不漏触发、不回退且不重复触发。
