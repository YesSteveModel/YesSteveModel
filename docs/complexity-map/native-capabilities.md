# Native 能力层复杂度清单（NR）

本域的复杂度主要来自三类跨边界约束：JNI 调用期的内存所有权与异常隔离、按运行时 SIMD 宽度组织的热布局与并行渲染协调，以及归档借用、legacy 单向导入与音频 checkpoint 带来的跨语言状态生命周期。架构全貌见[Native 运行时总览](../architecture/native-runtime/overview.md)与[渲染总览](../architecture/rendering/overview.md)。

## JNI 边界与生命周期基础设施

### NR-01 一次性 JNI 登记与绑定
- **为什么存在**：动态库加载时需先校验全局 ABI 标记，再聚合静态 descriptor 排序并分组注册，状态机单向推进（`collecting → binding → bound/failed`）。
- **删掉会炸什么**：缺失或重复绑定难以在加载期暴露，运行时将触发不确定的 `UnsatisfiedLinkError` 或入口错绑。
- **可简化条件**：可替换为代码生成注册表或标准命名导出，但加载期 ABI 校验与一次性绑定语义不可省。
- **关键入口**：`NativeRuntime.load`、`JNI_OnLoad`、`EntryRegistry`、[运行时能力](../architecture/native-runtime/overview.md#jni-能力与结果交付)。

### NR-02 Packed buffer 与 typed handle 交接
- **为什么存在**：跨 JNI 传递输入字节、direct 顶点输出缓冲与不透明 native 对象时，需要统一描述内存范围、类型标签、RAII 接纳回滚以及 Java 侧 `reachabilityFence` 寿命保活。
- **删掉会炸什么**：错读越界内存或错转对象类型、GC 提前回收底层 direct buffer 导致悬空指针，或造成 native 堆内存泄漏与双重释放。
- **可简化条件**：内存安全边界不可删除；若统一改走单一所有权载体或 FFM（受限于当前 JDK/平台基线），可简化部分封装样板。
- **关键入口**：`BufferInput`、`BufferOutput`、`NativeObject.adopt`、`NativeHeapBuffer.adopt`、[JNI 与内存](../architecture/native-runtime/jni-and-memory.md)。

### NR-18 物理参数与骨输入的同步借用
- **为什么存在**　同一声明可以驱动多段、多轴。Java 按来源顺序取值，原生按对象更新，双方借[私有槽序](../architecture/native-runtime/overview.md#视觉物理资产与实体世界)对齐当步参数和纯动画姿态。
- **失配后果**　跨准备复用计划会把值写到错误部件，跨步借用数组会让后一个姿态覆盖前一个世界的输入。计划、原生资产与骨序随同一准备结果保活。每个世界同步复制自己的完整样本。
- **可简化条件**　常量资产无需计划和数组。动态资产的整批复制只有在两端能直接借用同一段存储且寿命仍覆盖整个提交时才可省去。

模板按同一骨序给出安装槽和采样槽。前者只在组装配置时消费，后者随步提交。把两批值合并到世界会迫使每个新来源重新组装，或让不同安装共享可变形状。独立世界只持有各自历史，配置在所有借用结束后释放。录制按同一次快照取阻尼前倍率，否则下一步就可能覆盖其纯动画输入。

### NR-03 Allocator 生命周期补偿
- **为什么存在**：常驻加载线程（loader holder）配合局部 `SystemAllocator`，用于绕开历史上观测到的 mimalloc TLS 生命周期析构问题。
- **删掉会炸什么**：若底层 allocator 在加载线程或短命 worker 退出时仍存在 TLS 析构缺陷，直接移除会导致进程内崩溃或内存破坏。
- **可简化条件**：一旦在目标平台与当前 allocator 版本上证实前提消失（见 [Q-02](#q-02)），可直接删除常驻加载线程与 `SystemAllocator` 分支。
- **关键入口**：`NativeLibUtil.loadLibraryOnLifetimeThread`、`SystemAllocator`、[Q-02](#q-02)。

### NR-15 JNI 错误收口
- **为什么存在**：C++ 异常不能跨 JNI/ABI 边界传播；统一 thunk 将异常与错误码收口为入口失败值，同时在设备默认配置查询中明确区分“查询失败/未知”与“合法低配”。
- **删掉会炸什么**：未捕获 C++ 异常直接终止 JVM，或调用方把失败哨兵值误当作合法句柄与有效配置继续提交。
- **可简化条件**：跨语言错误边界属于底层硬约束，不可删除；具体哨兵编码可按入口契约调整。
- **关键入口**：JNI 入口包装 thunk、[运行时能力](../architecture/native-runtime/overview.md#jni-能力与结果交付)。

## SIMD 烘焙、帧视图与并行渲染

### NR-04 能力相关 baked 热布局
- **为什么存在**：启动时探测一次 CPU SIMD 宽度，烘焙阶段按先序骨骼与 AoSoA 分组组织物理分区与 lane 容量，供渲染内核直接向量化遍历。
- **删掉会炸什么**：若移除布局变换但保留现有 SIMD 渲染器，会直接错读分组与 lane 边界；改为通用标量遍历则失去向量化前提。
- **可简化条件**：若渲染内核改为标量或 GPU 蒙皮，不再依赖 CPU 侧固定宽度 AoSoA 分组，可移除整套多宽度热布局。
- **关键入口**：`InitCpuInfo`、`BakeModel`、`BuildBoneHierarchy`、`CubeGroup`、[烘焙与分区](../architecture/rendering/overview.md#几何烘焙分区与缓存归属)。

### NR-05 私有 serialized baked cache
- **为什么存在**：烘焙热布局依赖内容、平台、SIMD 宽度与 ABI，为避免每次启动重烘焙而落盘缓存；重开时先过开发版本门禁再逐项校验宽度、层级与容量，命中则从单次校验取得的数据直接解码，区域 Bake 缓存由客户端资源运行时按实际存储区持有，并借由独占文件与短索引事务发布（关联 `MN-05`/`MN-27`/`MN-28`）。
- **删掉会炸什么**：仅删隔离与校验规则会导致跨 SIMD 宽度或跨 ABI 误复用而崩溃；删除整个缓存层则每次冷启动均需重新烘焙。
- **可简化条件**：若冷烘焙耗时足够低（尤其对常驻默认模型）或改为读取统一逻辑布局后内存中转换，可裁掉磁盘序列化与按能力分裂的缓存目录。
- **关键入口**：`BakedModelCache`、`SerializeBakedModel`、`ReadBakedModel`、[派生物缓存](../architecture/model-management/storage/derived-artifacts.md)。

### NR-06 原地帧状态与 Java 借用 view
- **为什么存在**：每帧骨骼提取（整模与局部子树）在 native 侧原地复用 poses、indices 与 scratch 内存，向 Java 返回地址借用视图，避免逐帧分配与大块拷贝；任一提取或发布失败即撤销消费资格。
- **删掉会炸什么**：打破“在下一次 `extract`/`invalidate`/`close` 前完成消费”的有效期约束，会读取错帧数据或悬空地址。
- **可简化条件**：若每帧改为返回独立快照副本，可消除跨语言借用时序约束，代价是增加每帧内存分配与复制。
- **关键入口**：`ModelState::Extract`、`ModelState::ExtractSubtree`、`NativeModelState`、[帧执行](../architecture/rendering/overview.md#资源与状态)。

### NR-07 可见工作计划缓存失效
- **为什么存在**：仅骨骼姿态变化而可见骨骼集合不变时复用 `RenderSchedule`，但失效键必须覆盖烘焙身份、worker 数量与完整可见骨骼序列。
- **删掉会炸什么**：若仅按骨骼数量判重，会漏检等长成员替换（如左右子树交替），导致漏画或错画。
- **可简化条件**：若实测每帧重算 `RenderSchedule` 耗时可忽略，可直接删除整层缓存及失效比对。
- **关键入口**：`ModelState`、`RenderSchedule::Update`、[帧执行](../architecture/rendering/overview.md#帧状态发布与借用)。

### NR-08 固定 worker 输出区间
- **为什么存在**：并行渲染以不可拆分的 `CubeGroup` 为单位，在执行前为各 worker 预分配互不重叠的顶点输出区间，避免写阶段原子竞争。
- **删掉会炸什么**：并行 worker 写入同一顶点缓冲时会相互覆盖。
- **可简化条件**：只有退回单线程 inline 渲染，才可取消输出区间隔离；改为 append/prefix-sum 只是迁移协调形态。
- **关键入口**：`RenderSchedule::Update`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### NR-09 Worker 依赖与完成协议
- **为什么存在**：进程级线程池由调用线程兼任 worker 0，通过 ready/completion 信号协调骨骼与顶点阶段依赖，并按平台采用桌面 spin / Android wait 策略。
- **删掉会炸什么**：删除阶段同步会让后续顶点计算消费尚未写完的骨骼矩阵。
- **可简化条件**：若实测单次 draw 的 CPU 计算量不值得 fork-join，可退回纯 inline 执行并整体删除线程池与多调度模式（关联 [Q-01](java-animation-and-integration.md#q-01)）。
- **关键入口**：`DetermineRenderSchedulingMode`、`ParallelExecutor`、`renderer::Render`、[帧执行](../architecture/rendering/overview.md#帧状态发布与借用)。

### NR-10 单 draw 透明暂存与重排
- **为什么存在**：并行分散产出的透明面无法保证绘制顺序，因此两个透明分区先写入共享 scratch 与深度键数组，在当前 draw 末尾按中心深度重排再复制到输出缓冲（shadow pass 跳过重排）。
- **删掉会炸什么**：透明面按任务完成或生成顺序混合，出现明显前后穿透错误；共享 scratch 也连带限制了渲染入口当前的串行调用前提。
- **可简化条件**：若透明排序移交 GPU（OIT 等）或改为单线程按序提交，可移除 CPU scratch 与重排；将 scratch 改为调用期私有可解除全局串行限制。
- **关键入口**：`TranslucentProxyBuffer`、`renderer::Render`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### NR-16 预留容量空洞清理
- **为什么存在**：配合 `NR-08` 的固定预留区间提交策略，被剔除而未写入的顶点槽位必须清零，透明缓冲区空位需填无效排序键。
- **删掉会炸什么**：上一轮残留的缓冲区垃圾字节会被当作本帧有效顶点提交到宿主场景。
- **可简化条件**：若改为紧凑输出实际写入长度而非提交整段预留区间，此补偿机制自动消失。
- **关键入口**：native 顶点输出、`TranslucentProxyBuffer`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

## 归档、Legacy 导入与音频编解码

### NR-11 Archive 提取缓存借用
- **为什么存在**：归档包装层复用内部提取缓冲区并返回借用视图，以减少逐文件解压的分配与复制。
- **删掉会炸什么**：若保留借用契约却释放缓冲会产生悬空引用；调用方若未在下一次 `getFile` 前完成拷贝，会静默读到被后续文件覆盖的字节（直接牵连 `AP-01`）。
- **可简化条件**：改为每次提取返回调用方独占的字节副本，即可彻底消除跨语言时间耦合（7z solid-block 解压缓存本身由算法决定，独立保留）。
- **关键入口**：`NativeArchive.getFile`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-12 Legacy 有界 buffer ingress 与流式解码
- **为什么存在**：Java 侧按文件长度把 legacy v3 文件一次读入有界 direct buffer 并拦住短读，native 侧借用该视图同步完成 checksum、分块解密、dirty-zstd 还原与按需明文解压，不维护全局状态或额外线程。
- **删掉会炸什么**：取消大小上限、短读检查或结尾校验会让截断或恶意膨胀输入进入解码器。
- **可简化条件**：只要仍需支持 legacy v3 导入，输入边界校验不可省；若彻底退役 legacy 格式导入，可整段移除。
- **关键入口**：`NativeLegacyImporter.invoke`、`ContainerReader`、`legacy::Import`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-13 Legacy typed projection 与整体结果 owner
- **为什么存在**：legacy 解码后直接向当前 Schema 单向投影为 `ImportResult`（执行字段携带源程序文本，图像与规范化音频块走独立 payload，Projector 为音频块分配 blob ID 并写入 Manifest 引用），JNI 编码 descriptor 并由单一 `ResultOwner` 保活所有产出 direct buffer，避免在 native 维护第二套持久化格式权威。
- **删掉会炸什么**：引用与 payload 错配、悬空 buffer、Java 访问已释放字节或丢失结构化诊断；若改为 native 直接写当前容器，会复制一套 Java 侧格式权威。
- **可简化条件**：退役 legacy 导入后可整体删除。
- **关键入口**：`conversion::Convert`、`ProjectSounds`、`ResultOwner`、`NewSuccessResult`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-14 统一 Ogg 时间轴、不可变 checkpoint 与独占 Opus decoder
- **为什么存在**：音频 inspect、R/T 归一化、legacy 分类与渐进播放必须对齐同一套严格 Ogg page/packet 时间轴；首块解码排空后深拷贝 codec 与 parser 状态生成不可变 checkpoint，使客户端缓存首块 PCM 后可按需恢复独占 decoder 续播尾块（关联 `MN-25`、`AN-20`）。
- **删掉会炸什么**：缺少状态深拷贝会导致首块与尾块接缝重复或丢帧；共享活跃 decoder 会导致并发播放的游标与关闭竞争。
- **可简化条件**：若客户端不再做“首块 PCM + 按需续解”缓存（例如全部完整解码缓存或每次从头解码），可连同 checkpoint 序列化、恢复与内存计价一并删除。
- **关键入口**：`InspectAudio`、`NormalizeAudio`、`OpusAudioCheckpoint`、`OpusDecoder.Checkpoint`、[JNI 与内存](../architecture/native-runtime/jni-and-memory.md#音频-checkpoint)。

### NR-17 Legacy 图片的解码期表示归约
- **为什么存在**：legacy 解码产出完整 `LegacyModel` 驻留内存，在读出图片字段时立即按用途（texture/gui/avatar/icon/thumbnail）准备目标编码、复用合法压缩图、对同一 blob 同用途去重并做 round-trip 校验，控制峰值内存并拦住非法编码。
- **删掉会炸什么**：整份模型长期滞留巨量未压缩 RGBA32 像素或重复编码同一张图；去掉 round-trip 校验会向下游交付损坏图片。
- **可简化条件**：若 legacy 导入改为事件流式写出或退役 legacy 导入，可移除解码期提前归约（效果与策略评估见 [Q-04](java-assets-and-presentation.md#q-04)）。
- **关键入口**：`ParseImage`、`PrepareImage`、`ValidatePreparedImage`、`ImageCollector`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

## 待确认问题

### Q-02
**`NR-03` Allocator 生命周期补偿的前提尚未证实。** `NativeLibUtil.loadLibraryOnLifetimeThread` 与 `SystemAllocator` 的注释均指向规避 mimalloc TLS 生命周期问题，但缺少基于当前 allocator 版本与线程退出顺序的可复现证据链。在明确复现触发条件或正式确认退役前，既不能视为历史死代码直接删除，也应避免继续扩大 `SystemAllocator` 的使用面。
