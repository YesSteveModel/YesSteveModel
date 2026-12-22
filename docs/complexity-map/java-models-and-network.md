# Java 模型、资源与网络复杂度清单（MN）

核心张力：可热重载的完整目录发布、只读来源前提下的精确派生物与跨进程回收、非阻塞主循环下的资源/音频生命周期，以及会话隔离下的有界分片传输与状态同步。架构全貌见[模型管理总览](../architecture/model-management/overview.md)、[网络总览](../architecture/network/overview.md)与[运行时总览](../architecture/runtime/overview.md)。

## 目录、身份与配置接纳

### MN-01 增量 candidate 与单点发布
- **为什么存在**：扫描与热重载在 owner 锁外完成归并、建索引与快照构造，由 owner tick 单点发布；损坏分支保留健康兄弟与旧项，按 CACHE 根分组执行删除门禁并记录来源根，区分暂缺与双缺失；预热订阅仅记通知。
- **删掉会炸什么**：直接暴露增量写入会出现新旧混合目录；主线程归并会线性放大卡顿；全局同步屏障会让单目录错误拖垮健康根。
- **可简化条件**：取消热重载或接受全量重建阻塞/整批失败，可裁掉增量归并与分组门禁（单点快照发布仍需保留）。
- **关键入口**：`ReloadableModelCatalog.ActiveScan`、`CatalogReconciler.resolveIncremental`、`ResolvedContent`、[Catalog 总览](../architecture/model-management/catalog/overview.md#seam-contract)。

### MN-02 单一目录投影与分阶段激活
- **为什么存在**：服务端全量交付目录操作，客户端在写窗口应用并单点切换：`ACTIVE` 用已接纳目录授权，`DECLINE` 用同规则仅生成 `ModelId` 许可而内容仍取本机，`LOCAL`/主菜单跟随本地快照。远端先经 metadata 激活再按需拉取目标，并以 `MemberIncarnation` 隔离成员替换/换表示、以 `PreviewRevision` 仅驱动缺图观察；授权撤销时仅标记受影响使用，旧安装按 `MN-10` 退役。设备尺寸限制在[身份解析和表示激活](../architecture/model-management/sessions/overview.md#目录权威与内容激活)之后的[新取得](../architecture/model-management/client-resources/overview.md#申请与观察)阶段判定，避免命名模型误走旧替代或集成服按主机撤销发布，限额变化无需重激活。
- **删掉会炸什么**：单条坏项拖垮整批激活；metadata 就绪被误当模型可用；合并两类版本会让修图误撤在途拉取或让热缓存绕过撤权。
- **可简化条件**：仅当放弃“按需分发 + 运行期动态授权”时可合并分阶段激活；当前单一投影与版本拆分属可替换实现。
- **关键入口**：`ClientCatalogProjection`、`ClientModelSession`、`RemoteCatalogActivation`、`ClientCatalogSnapshot`、[会话与目录](../architecture/model-management/sessions/overview.md)。

### MN-03 业务身份与精确表示分离
- **为什么存在**：目录保留完整 `ModelId`、位置与权限，内容表示独立绑定：命名身份仅允许同 `ContainerId` 本地替代，hash 身份保留已验证同源替代例外。
- **删掉会炸什么**：放弃精确匹配会混用同名异内容模型；取消 hash 同源例外会增加同源重封装的重复下载。
- **可简化条件**：产品层若统一要求全来源字节级精确匹配，可移除非精确候选与例外分支。
- **关键入口**：`ModelId`、`RemoteCatalogActivation`、[模型身份决策](../product-decisions/decisions/model-identity.md)。

### MN-31 配置整体接纳与目录分类
- **为什么存在**：在 Forge 自动纠错回写前整体校验授权规则并隔离接纳副本，主循环按有效表重分类目录并复审失权选择；首次出错封闭用户目录，重载出错保留上份有效配置。
- **删掉会炸什么**：非法配置被静默纠错为空表导致意外放权/清空，或出现新旧策略混用。
- **可简化条件**：宿主配置原生支持事务式全量校验与原子切换时，可移除独立接纳副本与隔离层。
- **关键入口**：`ServerConfigSpec`、`RestrictedModelPolicy`、`ServerModelService`、[会话与授权总览](../architecture/model-management/sessions/overview.md)。

## 存储边界、派生物与持久化

### MN-05 精确来源、按需探块与异步持久化
- **为什么存在**：内容绑定固定实际来源与区域，内联文件打开时核对布局与总长，普通 payload 消费时核验；`converted` 坏读按生产实例精确撤销；远端按存储表示键跨模型复用内存接力与磁盘块，核对长度与摘要（至多解压一次）后先交付共享字节再异步写盘，任务终止仅注销自身。
- **删掉会炸什么**：按 key 无条件移除会误杀新重建或同键在途写；跳过先验后交付会暴露半份或损坏数据。
- **可简化条件**：仅单进程且无同键并发重建/异步落盘时可省实例标识与独立登记；精确校验不可省。
- **关键入口**：`ContentStorageBinding`、`ConvertedObjectStore`、`RemoteModelStore`、`RenderTargetChunkPlan`、[精确读取](../architecture/model-management/storage/overview.md#用户来源与精确读取)、[Remote 落盘映射](../architecture/model-management/storage/overview.md#独立图片与提交资格)。

### MN-22 Cache 的受检路径边界
- **为什么存在**：缓存根固定实际路径并逐段复核目录身份与类型；读取对最深父目录解析一次后以 `NOFOLLOW` 打开叶并在已开 channel 上校验；预留、移动与失败清理分别复核父链/自有叶，跨提交仅保存目录观察与暂存叶身份。
- **删掉会炸什么**：目录内存在符号链接或并发替换时会越界读写或误删用户目录外文件。
- **可简化条件**：缓存整体迁入单嵌入式数据库或严格隔离沙箱后，可移除逐段路径守卫。
- **关键入口**：`DirectoryAccess`、`CacheDirectoryGuard`、`AtomicSharedCache`、[持久化实现](../architecture/model-management/storage/overview.md#固定区域与目录观察)。

### MN-24 CACHE 根连续保护与两池周期回收
- **为什么存在**：同根多实例共用登记，借 SQLite 接纳与持续 `SHARED` 锁保护活跃消费者；首扫合格后以根写锁串联 native 接纳、72h/revision 周期的 `converted`/`bake` 两池独占回收与共享保护恢复；必要查询失败阻止回收（`UNKNOWN` 仍允许 ABI/schema 清理），维护预约走独立 DB 作业并由宿主 tick 消费。
- **删掉会炸什么**：失去排他窗口会误删他进程在读派生物，或导致过期缓存无限增长。
- **可简化条件**：改为每进程独立缓存目录或取消磁盘派生物缓存，可移除跨进程锁与根级协调。
- **关键入口**：`NativeCoordination`、`CacheRootCoordinator`、`CachePruner`、`CacheMaintenance`、[存储总览](../architecture/model-management/storage/overview.md#共享存储与清理)。

### MN-27 本地执行绑定与独立输入
- **为什么存在**：冻结声明、主体计划与用途（GUI 解释 vs FULL AOT、`main` vs `arm`）决定本地执行身份；GUI/FULL 共享未绑定动画块，FULL 按验证容器、默认投影与编译环境查找制品并按结构位置绑定；`RegionalBakeStores` 按区域持有 Bake 缓存，[特效阶段源码](../architecture/model-management/storage/derived-artifacts.md#特效阶段源码)跨来源共享内存，派发时固定待查来源，按实际查过且仍有资格的来源受理写回，已受理工作独立收尾；冷暖加载核对字典并按内存/磁盘实例精确退休坏命中；`AnimationStore` 以保护 pin 守住存活期至最后真实借用归还。
- **删掉会炸什么**：混用身份会导致 AOT 错绑；去掉保护 pin 会在使用中释放后端或在兼容换肤时误清私有态。用程序命中推断写入权会使后来者越过原区域权限。
- **可简化条件**：放弃 AOT 统一走解释执行，或合并 GUI/FULL 执行模型，可砍掉双产物持久化与隔离表。
- **关键入口**：`AnimationStore`、`ExpressionBinding`、`AnimationInputStore`、`ExpressionArtifactStore`、`RegionalBakeStores`、[客户端资源总览](../architecture/model-management/client-resources/overview.md#动画资源所有权与退休)。

### MN-28 Typed 业务资源与短事务
- **为什么存在**：存储拆为 Catalog、PlayerData、Remote、Bake 四类 SQLite 对象并独立预留文件编号，经有界 `DatabaseWork` 串行操作与封口；native 用 `epoch`/`revision` 隔离不兼容结构与能力，同一事务内按参数预算分片复用预编译语句；文件生成与刷盘移出事务外（中断可能留孤儿文件）。
- **删掉会炸什么**：混淆损坏与 Missing；关闭期并发访问已销毁句柄；长事务内做文件 I/O 锁死跨进程读写。
- **可简化条件**：缩减持久化索引种类或改用单 KV 存储，可合并四类对象与独立 `epoch` 协调。
- **关键入口**：`NativeCacheCatalog`、`NativePlayerData`、`NativeBakeIndex`、`DatabaseWork`、[存储总览](../architecture/model-management/storage/overview.md#数据库执行)。

### MN-29 UUID 偏好与恢复资格
- **为什么存在**：Local 与联机走统一恢复路径准备有效字典与初值，PlayerData 按 UUID 与发布身份定位 Roaming 作用域并按字段合并；Local 选模原子写入地址、ID 与纹理（临时 intrinsic 不覆盖），卡片核对可用纹理后再决定沿用生产者；首次继承按 donor 原子首填并以显式空值阻断；当前 `clear` 退休旧生产者并先入 FIFO；恢复采用须匹配原会话与当前操作，读取失败则以临时空范围运行并保留持久化值。
- **删掉会炸什么**：跨服或快切时迟到异步查询把旧值写回当前实体；读盘失败阻断运行。
- **可简化条件**：取消变量持久化与 donor 继承，或改为小文件同步直读，可移除 `scope` 资格校验与异步恢复。
- **关键入口**：`StorageQuery`、`PlayerPreferences`、`ClientSelectionOwner`、`PreferenceScope`、[偏好存储](../architecture/model-management/storage/preferences.md)、[选择总览](../architecture/model-management/selection/overview.md)。

### MN-30 偏好在途额度、覆盖与远端统计隔离
- **为什么存在**：高频偏好写入主线程按条数进有界 FIFO 并按同键归并；读取、`clear`、恢复与完整替换分段截断归并并提前提交；每段共享事务按实际 `CommitState` 维护覆盖且不自动重放，失败覆盖超限时淘汰旧项。远端 usage 在 `RemoteUsageBuffer` 合并真实消费时间且最多占一批 DB 执行，隔离统计洪峰。
- **删掉会炸什么**：同步写 SQLite 卡死主循环；无序写导致旧值覆新或复活已 `clear` 键；统计洪峰饿死玩家偏好写入。
- **可简化条件**：改为仅切模/退出时整块落盘，可移除合并覆盖视图与完成前缀队列。
- **关键入口**：`StorageWriteBuffer`、`RemoteUsageBuffer`、`ModelStorageInfra`、[偏好存储](../architecture/model-management/storage/preferences.md#周期提交与关闭)、[远端使用](../architecture/model-management/storage/overview.md#remote-使用事件)。

## 客户端资源生命周期与调度

### MN-06 Ready 可达性、独立 lease 与 unused LRU
- **为什么存在**：就绪渲染目标跨实体/页面复用，消费者归还 `lease` 后进入受上限约束的 unused LRU，淘汰仅撤缓存引用；最后强引用消失时渲染线程注销基础映射一次（宿主与 Oculus holder 各释所采组件），共享 native 与动画准备在最后引用或借用结束时回收。FULL 在闲置期间也持有特效引用，按目标数限制闲置缓存无法直接限制显存占用。
- **删掉会炸什么**：合并多层回收会击穿仍在绘制的消费者；按地址或总 lease 淘汰导致误复用或活跃抖动重建。
- **可简化条件**：安全共享与容量上限属硬需求；具体 LRU 与回收组织可替换。
- **关键入口**：`ModelRenderTargetCache`、`ResourceLease`、`ModelRenderTarget`、`PublishedTextureBinding`、[四层回收](../architecture/model-management/client-resources/overview.md#引用撤销与物理关闭)。

### MN-07 Domain 有限工作与 owner-tick 提交
- **为什么存在**：Catalog 与两端 runtime 各自限流在途容量，计算 worker 不等网络/宿主；集成服目录可由客户端 tick 推进，手动重载回执留发起服务端 tick；客户端设本地玩家专用 worker，调度器管迁移排空而业务 owner 保取消与终态权威。
- **删掉会炸什么**：大批量扫描或远端加载饿死本地玩家，或调度器演变为失控的第二状态权威。
- **可简化条件**：按实测吞吐可将专用 worker 收敛为优先级队列，但计算与主循环隔离不可省。
- **关键入口**：`ClientResourceScheduler`、`ServerResourceRuntime`、`ClientModelRenderTargetManager`、[运行时总览](../architecture/runtime/overview.md#客户端资源调度)。

### MN-08 Required default 内存闭合与固定驻留
- **为什么存在**：默认模型在服务发布前就要备齐所有 FULL 目标，GUI 直接复用。此时尚无常规帧，私有服务借宿主队列分批推进设备准备。
- **删掉会炸什么**：若启动等待服务发布后才会执行的工作，默认模型和服务会互相等待。
- **可简化条件**：若宿主在发布完成前可稳定提供渲染帧，就可复用普通帧调度。
- **关键入口**：`BuiltinModelCatalog.generateDefault`、`ManagedContainer.openResidentDefault`、`ClientModelRenderTargetManager.startRequired`、[默认模型](../architecture/model-management/client-resources/default-model.md)。

### MN-17 独立 interest、精确 Flight 与离线升权
- **为什么存在**：申请方用单一 `ResourceLease` 观察 Pending 与终态；在途共享匹配完整 `ReadyKey` 与 `workOwner`，`ONLINE` 可并入同键 `OFFLINE` 并在本地缺块时直接续接在线补块；单方取消仅撤自身 interest，最后退出撤销命中并取消底层工作，迟到独占产物在交接点关闭。
- **删掉会炸什么**：缺少 Flight 封口会让迟到产物污染缓存，或因停止轮询永久泄漏后台产物与配额。
- **可简化条件**：取消离线升权与动态提权可省接力与迁移路径；在途去重与迟到封口为最小集合。
- **关键入口**：`ResourceLease`、`ModelRenderTargetCache`、`PreparedTargetCache`、`ModelContent.PreparationInputs`、[资源所有权](../architecture/model-management/client-resources/overview.md)。

### MN-18 Sample-ready 纹理发布与 host ownership 移交
- **为什么存在**：FULL 在基础纹理解码前等待静态特效，减少跨帧暂存。宿主接管基础图和 Oculus 组件时仍可能换代，接管前后都要复核实际上下文和完成代。仅比较纹理上限会漏掉等上限换代。
- **删掉会炸什么**：提前交付会让首个动作缺少特效。接管失败后若遗漏候选持有的共享引用，后续目标退出也无法回收对应资源。
- **可简化条件**：若宿主保证接管期间设备和模型资格稳定，可省去回调后的复核。
- **关键入口**：`HostTexturePublisher.publish`、`PublishedTextureBinding.close`、`ModelRenderTargetCache.finishSuccess`、[资源所有权](../architecture/model-management/client-resources/overview.md#ready-与宿主交接)。

### MN-19 Ordinary publication 的延后 admission
- **为什么存在**：worker 完成的普通资源分本地玩家与后台队列暂存，渲染 owner 每 tick 在固定条数预算内处理基础纹理接管与发布，过期和失败也计入预算。特效准备另按[外帧额度](../architecture/rendering/overview.md#特效设备服务)推进，避免 tick 数量改变静态上传上限。
- **删掉会炸什么**：多远端模型同帧集中上传导致掉帧；仅计成功项会让失败突发绕过限流。
- **可简化条件**：实测上游并发已收敛或上传耗时可忽略时，可合并队列或移除延后缓冲（保留 `MN-18`）。
- **关键入口**：`ModelRenderTargetCache`、[运行时总览](../architecture/runtime/overview.md#客户端资源调度)。

### MN-20 Exact 失败记忆与显式重试资格
- **为什么存在**：失败 Flight 立即离表，改由 `EntityModelBinding` 按精确请求/内容记安装与不可恢复求值失败、`ModelFailureRegistry` 按内容/阶段/资源记懒加载失败，仅在重载、改权或重选等条件变化时恢复重试。
- **删掉会炸什么**：无记忆会每 tick 无限重试坏模型引发风暴；键过粗会误杀已修复新内容。
- **可简化条件**：防无限重试属硬需求；放弃细粒度阶段区分可合并为单维失败表。
- **关键入口**：`EntityModelBinding.synchronize`、`ModelFailureRegistry`、`ClientModelRenderTargetManager.resourceFailures`、[会话与恢复资格](../architecture/model-management/sessions/overview.md#失败与恢复资格)。

### MN-25 target 首块准入、精确渐进取得与 PCM/checkpoint 保留
- **为什么存在**：同 target 不同纹理共享音频首块读取与前缀校验；播放按精确 chunk 渐进拉取尾块并在热命中时复核授权；统一缓存以完整 PCM 或“首块 PCM + checkpoint”两种原子形态配合 receipt、TTL/LRU 与活跃预算计价（关联 `AN-20`、`NR-14`）。
- **删掉会炸什么**：跳过热命中授权复核会越权播放；共享活跃 decoder 会串扰时间线；漏算 checkpoint 内存会击穿预算。
- **可简化条件**：改为播放时全解或仅缓存完整 PCM，可移除前缀形态、checkpoint 计价与双域交接。
- **关键入口**：`TargetSoundResources`、`VerifiedChunkAccess`、`AudioRetentionCache`、`AudioRuntimeCapacity`、[音频总览](../architecture/model-management/audio/overview.md#pcm-保留与工作集)。

### MN-32 启动目标汇合与一次性交接
- **为什么存在**：首 tick 无玩家期固定模式与账户，汇合偏好查询与本地 Catalog 后做一次离线 FULL 预热并持短期 lease；Pending 可一次性交接给首个兼容同账户 `LOCAL` 会话复用 `workOwner`，Ready 归还走普通保留，其他连接隔离。
- **删掉会炸什么**：漏汇合会丢失先到输入；缺少交接身份会跨世界错接；无一次性边界会在重载时重复无效预热。
- **可简化条件**：纯性能优化；冷启动实测收益不足可直接整体删除 `StartupModelWarmup`。
- **关键入口**：`StartupModelWarmup`、`ClientModelService`、[运行时总览](../architecture/runtime/overview.md#启动模型一次性预热)。

## 选择状态与网络传输

### MN-10 选择操作与实体安装
- **为什么存在**：`ClientSelectionOwner` 在 Local 与联机均直接从 Manifest 与默认源准备有效 `MAIN` 字典和初值（不前置依赖 FULL）并在写窗口提交；`ClientDemandCoordinator` 只管意图，`EntityModelDemand` 派生候选并由世界 tick 在独占安装窗口交付；受连接许可约束的安装按 holder 与请求登记并在安全窗口退役旧安装；轮盘与事件核对来源实体和操作后更新基线。
- **删掉会炸什么**：Pending/失败期丢失旧画面、迟到候选覆盖新选择，或同值重选未重置私有动画态。
- **可简化条件**：保留“加载/失败维持旧表现”就需要分离 desired 与 installed；候选与重试封装可随需求规则继续收窄。
- **关键入口**：`ClientSelectionOwner`、`ClientDemandCoordinator`、`EntityModelDemand`、`EntityModelBinding`、[选择反馈](../architecture/model-management/selection/overview.md#选择反馈)。

### MN-33 轮盘确认与实际选择提交
- **为什么存在**：[重置](../architecture/model-management/selection/overview.md)允许点击后关页，提交时须核对原安装与完整选择对象；完整选择同时让已有观察者获得重装机会（未随包发送的本地值不能以数值相等判停）。
- **删掉会炸什么**：只核模型名无法区分同值重装，只核操作号会漏判兼容换肤，过期确认意图会被误提交。
- **可简化条件**：仅当确认与提交处于同一不可重入写窗口时，才可合并检查。

### MN-11 精确会话、业务资格与迟到隔离
- **为什么存在**：`ClientSessionScope` 绑定精确 `Connection`，换连同步退休旧会话全部子系统，延迟回调按原连接过滤、未采用独占产物原交接点收尾；业务资格于 Hello `ACCEPT` 提交后生效，目录失败仅关激活/传输/补图而不中断状态同步；发布与传输各自维护连接内序号（观察版本归 `MN-02`）。
- **删掉会炸什么**：切服串服或旧回调污染新会话；不兼容协议被误接纳；目录故障连带打断正常状态同步。
- **可简化条件**：连接隔离与局部失败边界源自产品约束，不可删除。
- **关键入口**：`ClientModelService`、`ClientSessionScope`、`ClientConnectionProtocol`、`ServerModelService`、[传输与会话](../architecture/network/overview.md#连接业务资格与撤销)。

### MN-12 Typed admission 与业务局部 assembly
- **为什么存在**：metadata、主目标分块、弱关联预览图、管理查询与补图上传的自然键、权限门禁与终态语义各异（如预览图无 hash、动态 final range 与 `ABSENT`），因此按类型立独立负责方并在取数前整份校验 descriptor。
- **删掉会炸什么**：接受半份/越权/错配数据，或给弱关联预览图强加虚假 hash 权威。
- **可简化条件**：移除管理补图上传或独立预览图传输可裁对应分支；主分片校验不可省。
- **关键入口**：`ServerAssetTransfers`、`ClientAssetTransfer`、`RenderTargetChunkPlan`、[资产传输](../architecture/network/overview.md#帧准入与类型化交付)。

### MN-13 仅超帧 action 的顺序 children
- **为什么存在**：将物理帧严控在 30 KiB 内，仅当完整 descriptor 超限时才由父动作顺序派生有限子传输并汇总终态；取消父动作仅止未启动子项，不回滚已提交精确缓存。
- **删掉会炸什么**：无汇总丢失完整终态；全量拆包成倍放大控制帧与传输 ID 开销。
- **可简化条件**：宿主放宽单包预算且常规 descriptor 不超限时可收窄触发面，极大模型仍需分片兜底。
- **关键入口**：`ClientAssetTransfer.MetadataAction`、`ClientAssetTransfer.ModelAction`、[网络总览](../architecture/network/overview.md#超帧动作与子传输)。

### MN-14 单一 accepted dispatch 与 range capability
- **为什么存在**：入队即移交数据源所有权，全局发送 worker 统一托管玩家 FIFO、游标、限速背压、重试与释放，仅在当前游标构造有界帧并用 `RangePacket` 三类 capability 统一包装字节、共享 lease 与文件区间。待发目录/许可/追踪快照在 FIFO 占单名额并按最新完整视图重打包；`ACTIVE` 目录超限时按依赖分组逐批推进基线并保留未变成员，永久失败则封口依赖队列。
- **删掉会炸什么**：提前组全帧撑爆服务端内存；多处控游标/关闭导致重发、漏段或双重释放；背压恢复不重打包会丢失最新视图。
- **可简化条件**：大文件分发必需统一背压与有界构造；取消反向补图上传可移除客户端反向上传游标。
- **关键入口**：`RangePacket`、`ResourceDispatchWorker`、`ModelSessionDelivery`、`ServerAssetTransfers.submit`、[网络总览](../architecture/network/overview.md#传输接管与发送终态)。

### MN-16 当前选择、追踪发送与安装等待
- **为什么存在**：服务端 capability 独占已提交选择，session 持资格与请求序号，目录发布仅更新恢复输入；普通玩家指派先交零 intent 外观并分别通知观察者（ID 9）与本人（ID 19），仅权威外观一致的回应接续 producer。目录/许可入队后轮流补送本人处置（先验登录/respawn 推进的实例再验序号）与追踪快照（每配对仅留一项待发，非玩家随宿主开关失效过期 ID 26/27）。远端安装前以有界队列（64/选择、4096/连接）按序暂存 delta（仅写自身字段免抹 `sync` 副作用）与 `sync`，本体 replay 后再提交连接额度与载具投影。
- **删掉会炸什么**：无等待队列会在切模加载期丢 `sync` 或覆写其观察字段；不验本人实例会在重生/重连交错时错用旧序号。
- **可简化条件**：产品若允许远端加载期直接丢弃瞬时 `sync` 且不保序，可删除 `PendingRemoteReplay`。
- **关键入口**：`ModelInfoCapability`、`EntityModelInfoCapability`、`PlayerStateHandler`、`ModelSessionDelivery`、`ClientPlayerStateOwner`、`PendingRemoteReplay`、[玩家状态同步](../architecture/network/player-state.md)。

### MN-26 ConfigAction shared semantics 与三端门禁
- **为什么存在**：`ConfigAction` 由已校验模型、目标、配置与事件契约派生共享语义，服务端重建授权，接收端复核路由；`ysm.sync` 轻量化按当前选择转发，不带摘要且远端仅交付已安装匹配 handler。
- **删掉会炸什么**：服务端不复算允许客户端伪造越权动作；接收端不复核会在未同步/切模期错触 handler。
- **可简化条件**：只要服务端负责授权 `ConfigAction`，三端语义校验不可省。
- **关键入口**：`SharedExpressionSemantics`、`ExpressionProtocol`、`ControlHandler`、`ClientPlayerStateHandler`、[Protocol V1](../standards/protocol-v1/README.md#expression-action-与本地求值)。

## 待确认问题

### 存储吞吐与换代冷启动成本
- **缺少代表性实测**：SQLite 连接复用（`MN-28`）、大规模目录授权分类（`MN-31`）、偏好恢复尾延迟、远端补块异步落盘写放大、在途接力命中率与启动预热收益均缺主循环实测。
- **独占写盘与 epoch 换代代价**：`MN-05`/`MN-28` 以“先写全文件再短事务交索引”替代同 key 锁，并发写允许重复生产与孤儿文件（`MN-24` 清理与远端预算独立）；`epoch` 换代触发索引冷启动且不顺带清理旧版目录文件。

### 实机多端与异常组合边界
- 真实 Forge 联机下的跨选择迟到消息、跨 UUID/跨世界偏好恢复、清除重选失败，以及 Android/macOS 断电恢复尚无实机基线；改动 `MN-11`/`MN-16`/`MN-29`/`MN-30` 需补齐验证。
