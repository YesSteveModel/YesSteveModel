# Native 能力层复杂度清单（NR）

核心张力：JNI 边界的内存所有权与异常隔离、按运行时 SIMD 宽度组织的热布局与并行渲染协调，以及归档借用、legacy 单向导入与音频 checkpoint 带来的跨语言状态寿命。架构全貌见[Native 运行时总览](../architecture/native-runtime/overview.md)与[渲染总览](../architecture/rendering/overview.md)。

## JNI 边界与生命周期基础设施

### NR-01 一次性 JNI 登记与绑定
- **为什么存在**：动态库加载期校验全局 ABI 标记，聚合静态 descriptor 排序分组注册，状态机单向推进（`collecting → binding → bound/failed`）。
- **删掉会炸什么**：缺失/重复绑定延迟至运行期爆出不确定 `UnsatisfiedLinkError` 或入口错绑。
- **可简化条件**：可换代码生成注册表或标准命名导出，但加载期 ABI 校验与一次性语义不可省。
- **关键入口**：`NativeRuntime.load`、`JNI_OnLoad`、`EntryRegistry`、[运行时能力](../architecture/native-runtime/overview.md#jni-能力与结果交付)。

### NR-02 Packed buffer 与 typed handle 交接
- **为什么存在**：跨 JNI 传递输入字节、direct 顶点输出与不透明对象需统一内存范围、类型标签、RAII 接纳回滚及 Java `reachabilityFence` 保活。
- **删掉会炸什么**：越界读写、错转类型、GC 提前回收 direct buffer 致悬空指针，或 native 泄漏/双重释放。
- **可简化条件**：内存安全边界不可删；迁移 FFM（受限于 JDK/平台基线）可减部分样板。
- **关键入口**：`BufferInput`、`BufferOutput`、`NativeObject.adopt`、`NativeHeapBuffer.adopt`、[JNI 与内存](../architecture/native-runtime/jni-and-memory.md)。

### NR-18 物理参数与骨输入的同步借用
- **为什么存在**：单声明可驱动多段多轴，Java 按来源取值、native 按对象更新，借[私有槽序](../architecture/native-runtime/overview.md#视觉物理资产与实体世界)对齐参数与纯动画姿态。模板按同骨序区分安装槽（组装配置消费）与采样槽（随步提交），计划/资产/骨序随同次准备保活；各世界同步复制完整样本并独立持历史，录制按同快照取阻尼前倍率。
- **删掉会炸什么**：跨准备复用计划写错部件，跨步借数组被下一世界覆写；合并两批槽会迫使新来源重装或让多安装共享可变形状；录制滞后采样会读到被覆写的纯动画输入。
- **可简化条件**：常量资产无需计划与数组；仅当两端能直借同段存储且寿命覆盖提交时可省整批复制。

### NR-03 Allocator 生命周期补偿
- **为什么存在**：常驻加载线程配局部 `SystemAllocator`，绕开历史上观测到的 mimalloc TLS 析构问题。
- **删掉会炸什么**：若目标平台/版本仍存 TLS 析构缺陷，移除会引发进程崩溃或内存破坏。
- **可简化条件**：在目标平台与当前 allocator 版本证伪前提后（见 [Q-02](#q-02)）可直接整体删除。
- **关键入口**：`NativeLibUtil.loadLibraryOnLifetimeThread`、`SystemAllocator`、[Q-02](#q-02)。

### NR-15 JNI 错误收口
- **为什么存在**：C++ 异常跨 JNI/ABI 传播会直接触发未定义行为/进程崩溃，统一 thunk 将异常与错误码收口为入口失败值，并区分设备默认配置的“查询失败”与“合法低配”。
- **删掉会炸什么**：未捕获异常直接终止 JVM，或失败哨兵被误当作有效句柄/配置提交。
- **可简化条件**：跨语言错误边界属硬约束，仅哨兵编码可按入口调整。
- **关键入口**：JNI 入口包装 thunk、[运行时能力](../architecture/native-runtime/overview.md#jni-能力与结果交付)。

## SIMD 烘焙、帧视图与并行渲染

### NR-04 能力相关 baked 热布局
- **为什么存在**：启动探测 CPU SIMD 宽度，烘焙期按先序骨骼与 AoSoA 分组组织分区与 lane 容量，供渲染内核向量化遍历。
- **删掉会炸什么**：保留 SIMD 内核却去布局变换会错读分组/lane 边界；退标量遍历则失向量化前提。
- **可简化条件**：渲染内核改标量或 GPU 蒙皮后可移除整套多宽度 AoSoA 布局。
- **关键入口**：`InitCpuInfo`、`BakeModel`、`BuildBoneHierarchy`、`CubeGroup`、[烘焙与分区](../architecture/rendering/overview.md#几何烘焙分区与缓存归属)。

### NR-05 私有 serialized baked cache
- **为什么存在**：热布局绑定内容、平台、SIMD 宽度与 ABI，落盘缓存避免每次冷烘焙；重开先过版本门禁再逐项校验宽度/层级/容量并从单次校验数据直解，按存储区借独占文件与短事务发布（关联 `MN-05`/`MN-27`/`MN-28`）。
- **删掉会炸什么**：删隔离与校验会跨宽度/ABI 误复用崩溃；删缓存则每次冷启重烘焙。
- **可简化条件**：冷烘焙足够快或改内存逻辑转热布局时，可裁磁盘序列化与按能力分裂目录。
- **关键入口**：`BakedModelCache`、`SerializeBakedModel`、`ReadBakedModel`、[派生物缓存](../architecture/model-management/storage/derived-artifacts.md)。

### NR-06 原地帧状态与 Java 借用 view
- **为什么存在**：整模与子树提取在 native 原地复用 poses/indices/scratch 并返回地址借用视图，消除逐帧分配拷贝；任一提取/发布失败即撤消费资格。
- **删掉会炸什么**：越过下一次 `extract`/`invalidate`/`close` 消费会读错帧或悬空地址。
- **可简化条件**：改返回每帧独立副本可消借用时序约束，代价是每帧分配与复制。
- **关键入口**：`ModelState::Extract`、`ModelState::ExtractSubtree`、`NativeModelState`、[帧执行](../architecture/rendering/overview.md#资源与状态)。

### NR-07 可见工作计划缓存失效
- **为什么存在**：仅姿态变化而可见骨不变时复用 `RenderSchedule`，失效键覆盖烘焙身份、worker 数与完整可见骨序列。
- **删掉会炸什么**：仅比骨数量会漏检等长成员替换（如左右子树交替）导致漏/错画。
- **可简化条件**：实测逐帧重算耗时可忽略时，可直接删除整层缓存与比对。
- **关键入口**：`ModelState`、`RenderSchedule::Update`、[帧执行](../architecture/rendering/overview.md#帧状态发布与借用)。

### NR-08 固定 worker 输出区间
- **为什么存在**：并行渲染以 `CubeGroup` 为单位，执行前为各 worker 预分配互不重叠的顶点输出区间，避免写期原子竞争。
- **删掉会炸什么**：并行写入同一顶点缓冲相互覆盖。
- **可简化条件**：退回单线程 inline 才可取消区间划分；改 append/prefix-sum 仅转移协调形态。
- **关键入口**：`RenderSchedule::Update`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### NR-09 Worker 依赖与完成协议
- **为什么存在**：进程线程池由调用线程兼 worker 0，以 ready/completion 信号协调骨骼与顶点两阶段依赖，桌面 spin / Android wait 分策略。
- **删掉会炸什么**：顶点阶段消费尚未写完的骨骼矩阵。
- **可简化条件**：实测单 draw 计算不值得 fork-join 时可退纯 inline 并删线程池（关联 [Q-01](java-animation-and-integration.md#q-01)）。
- **关键入口**：`DetermineRenderSchedulingMode`、`ParallelExecutor`、`renderer::Render`、[帧执行](../architecture/rendering/overview.md#帧状态发布与借用)。

### NR-10 单 draw 透明暂存与重排
- **为什么存在**：并行透明面无序产出，先写共享 scratch 与深度键数组，draw 末尾按中心深度重排再拷贝输出（shadow pass 跳过）。
- **删掉会炸什么**：透明面按完成序混合致前后穿透；共享 scratch 也约束了渲染入口串行前提。
- **可简化条件**：透明排序移交 GPU（如 OIT）或改单线程按序提交可去 scratch/重排；scratch 改调用私有可解串行限制。
- **关键入口**：`TranslucentProxyBuffer`、`renderer::Render`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

### NR-16 预留容量空洞清理
- **为什么存在**：配合 `NR-08` 整段预留区间提交，未写入剔除槽须清零，透明空位填无效排序键。
- **删掉会炸什么**：上轮残留垃圾字节被当作有效顶点提交。
- **可简化条件**：改为紧凑输出实际写入长度时自动消失。
- **关键入口**：native 顶点输出、`TranslucentProxyBuffer`、[顶点输出](../architecture/rendering/overview.md#顶点输出与宿主接管)。

## 归档、Legacy 导入与音频编解码

### NR-11 Archive 提取缓存借用
- **为什么存在**：归档包装层复用内部提取缓冲返回借用视图，减少逐文件分配拷贝。
- **删掉会炸什么**：保留借用契约却提前释放会悬空；调用方未在下次 `getFile` 前拷贝会静默读到被覆写字节（牵连 `AP-01`）。
- **可简化条件**：改返回调用方独占字节副本即可消除跨语言时序耦合（7z solid-block 缓存独立保留）。
- **关键入口**：`NativeArchive.getFile`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-12 Legacy 有界 buffer ingress 与流式解码
- **为什么存在**：Java 按长度一次读入有界 direct buffer 并拦短读，native 借用该视图同步完成 checksum、分块解密、dirty-zstd 还原与按需解压，无全局状态或额外线程。
- **删掉会炸什么**：截断或恶意膨胀输入进入解码器。
- **可简化条件**：支持 legacy v3 期间不可省；退役 legacy 导入后整段移除。
- **关键入口**：`NativeLegacyImporter.invoke`、`ContainerReader`、`legacy::Import`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-13 Legacy typed projection 与整体结果 owner
- **为什么存在**：解码后单向投影为 `ImportResult`（执行字段带源文本，图像与规范音频走独立 payload 并写入 Manifest 引用），JNI 编码 descriptor 并由单一 `ResultOwner` 保活全部 direct buffer，避免 native 复制第二套容器格式权威。
- **删掉会炸什么**：引用与 payload 错配、悬空 buffer 或丢失诊断；native 直写容器会分裂格式权威。
- **可简化条件**：退役 legacy 导入后整体删除。
- **关键入口**：`conversion::Convert`、`ProjectSounds`、`ResultOwner`、`NewSuccessResult`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-14 统一 Ogg 时间轴、不可变 checkpoint 与独占 Opus decoder
- **为什么存在**：inspect、R/T 归一化、legacy 分类与渐进播放共用严格 Ogg page/packet 时间轴；首块排空后深拷贝 codec/parser 生成不可变 checkpoint，支持缓存首块 PCM 后按需恢复独占 decoder 续播（关联 `MN-25`、`AN-20`）。
- **删掉会炸什么**：缺状态深拷贝致首尾接缝重/丢帧；共享活跃 decoder 致游标与关闭竞争。
- **可简化条件**：取消“首块 PCM + 按需续解”即可连同 checkpoint 序列化、恢复与计价一并删除。
- **关键入口**：`InspectAudio`、`NormalizeAudio`、`OpusAudioCheckpoint`、`OpusDecoder.Checkpoint`、[JNI 与内存](../architecture/native-runtime/jni-and-memory.md#音频-checkpoint)。

### NR-17 Legacy 图片的解码期表示归约
- **为什么存在**：解码期已知图片用途，可在展开像素前执行[纹理规格](../standards/model-schema/assets-and-validation.md#image-与-pbr-texture)与装饰图限制，超 WebP 边长者（含已压缩源）转 ZTX 并就地替换核对编码头，避免 `LegacyModel` 长期滞留未压缩像素。
- **删掉会炸什么**：JNI blob 描述符无用途，按装饰图限会误拒合法图集；桥两端仅验可承载范围并保留命名缩略图原限，尺寸错误以源文件序号定位防泄露任意诊断文本。
- **可简化条件**：legacy 改事件流式写出或退役后移除（评估见 [Q-04](java-assets-and-presentation.md#q-04)）。
- **关键入口**：`ParseImage`、`PrepareImage`、`ValidatePreparedImage`、`ImageCollector`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### NR-19 开发采集的延后收取
- **为什么存在**。Tracy 提交时序、嵌套端点发出序与跨帧完成时序不同，连接和 GL 上下文可以独立换代。
- **删减后果**。只凭数值查询号和当前连接归账会串帧或污染下次采集，直接等结果会改变待测负载。若丢失入口后按剩余空间逐行恢复，子调用会借用父调用的身份。
- **可简化条件**。若只测 CPU，可连同成对预留与延后收取一起移除 GPU 流。
- **入口**。[连接代](../architecture/native-runtime/overview.md#开发采集连接)、[查询所有权](../architecture/rendering/effects-gl-state.md#开发观测)。

### NR-20 着色器引用权限与阶段身份
- **为什么存在**。同一入口可处于不同读写位置，多个物理输出又可能共享一份作者接口。[无头校验](../architecture/native-runtime/overview.md#无头着色器校验)按权限复用，驱动与[区域源码](../architecture/model-management/storage/derived-artifacts.md#特效阶段源码)按实际输出复用。
- **删减后果**。仅按片段去重会让第一遍继承第二遍的读取权。按声明分别编译则让实例值、路径或尺寸变化重复占用准备名额。
- **可简化条件**。固定每个入口的唯一输入集和输出布局后，两层等价关系才可能合并。

## 待确认问题

### Q-02
**`NR-03` Allocator 生命周期补偿前提未证实。** `NativeLibUtil.loadLibraryOnLifetimeThread` 与 `SystemAllocator` 注释均指向 mimalloc TLS 析构问题，但缺少当前版本与线程退出序的可复现证据。确认前不可盲删，也避免扩大 `SystemAllocator` 使用面。
