# Java 模型、资源与网络复杂度清单（MN）

本域是 Java 侧协调机制最密集的区域，核心张力集中在四点：完整且可热重载的目录发布、用户只读前提下的精确派生物存储与跨进程回收、非阻塞主循环下的客户端共享资源/音频生命周期，以及短命会话隔离下的有界分片传输与状态同步。架构全貌见[模型管理总览](../architecture/model-management/overview.md)、[网络总览](../architecture/network/overview.md)与[运行时总览](../architecture/runtime/overview.md)。

## 目录、身份与配置接纳

### MN-01 增量 candidate 与单点发布
- **为什么存在**：热重载与启动扫描需在 owner 锁外完成目录归并、完整 index 与 snapshot 构造，再由 owner tick 单点接纳；损坏分支保留健康兄弟，损坏新项保留旧项，按 CACHE 根目录分组决定删除确认与发布门禁，有效组随快照记录已核验的配置来源根以区分可重试暂缺与已确认双缺失；本地客户端在目录 tick 返回后采用快照，预热订阅在发布栈内仅记录通知。
- **删掉会炸什么**：直接暴露增量写入会呈现新旧混合目录；把归并放回主线程会让卡顿随模型数量线性增长；改成全局同步屏障会因单目录错误阻塞其他健康根目录。
- **可简化条件**：若取消热重载或接受全量重建目录时的阻塞/整批失败，可缩减增量归并、分组门禁与进度视图，但完整快照单点发布仍需保留。
- **关键入口**：`ReloadableModelCatalog.ActiveScan`、`CatalogReconciler.resolveIncremental`、`ResolvedContent`、[Catalog 总览](../architecture/model-management/catalog/overview.md#seam-contract)。

### MN-02 单一目录投影与分阶段激活
- **为什么存在**：服务端先提交当前目录集合，Forge 交付完整目录操作，客户端会话在写窗口应用到基线并一次提交；`ACTIVE` 从已接纳目录读取运行许可，`DECLINE` 由同一服务端规则生成只含 `ModelId` 许可的完整视图并保持本机目录作为内容来源；目录 tick 返回后客户端 owner 用最新本地快照更新 `LOCAL` 与主菜单视图。远端成员经 metadata 激活后进入可消费目录，目标资源按需准备；`MemberIncarnation` 区分移除重加或换表示，`PreviewRevision` 仅控制缺图观察（修图通知不撤销同成员在途模型）；新获取按当前目录核对资格，`ACTIVE` 目录与 `DECLINE` 许可采用明确拒绝时标记受影响的世界模型使用，即使后续批次省略成员，旧安装仍按 `MN-10` 退役。
- **删掉会炸什么**：单个损坏条目会拖垮整个目录激活，metadata 就绪会被误当成完整模型可用，合并两类版本会让修图误撤在途模型请求，或导致热缓存绕过新收回的访问权限。
- **可简化条件**：只有放弃“按需分发 + 运行期动态授权”（与现有分发和权限决策冲突）才能合并分阶段激活；当前单一投影与观察版本拆分属于实现选择。
- **关键入口**：`ClientCatalogProjection`、`ClientModelSession`、`RemoteCatalogActivation`、`ClientCatalogSnapshot`、[会话与目录](../architecture/model-management/sessions/overview.md)。

### MN-03 业务身份与精确表示分离
- **为什么存在**：目录保留完整 `ModelId`、位置与访问权限，实际内容表示另行绑定：命名身份仅允许 `ContainerId` 完全一致的本地替代，hash 身份保留已验证同源替代例外。
- **删掉会炸什么**：取消精确匹配会混用同名但内容不同的模型；取消 hash 同源例外则会增加同源重封装模型的重复下载。
- **可简化条件**：若产品层统一改为“所有来源一律要求字节级精确匹配”（需重审身份与复用决策），可删除非精确匹配候选与例外分支。
- **关键入口**：`ModelId`、`RemoteCatalogActivation`、[模型身份决策](../product-decisions/decisions/model-identity.md)。

### MN-31 配置整体接纳与目录分类
- **为什么存在**：Forge 自动纠错并回写配置前，先整体校验原始授权规则列表并把接纳副本与文件监听隔离；主循环按当前有效列表重新分类目录并复审失去授权（grant）的选择；首次出错封闭用户目录，后续重载出错保留最近有效配置。
- **删掉会炸什么**：非法配置会被静默纠错为空表而意外放开或清空授权，或出现新旧策略混用的半生效状态。
- **可简化条件**：若宿主配置系统原生提供事务式全量校验与原子切换，可移除独立接纳副本与隔离层。
- **关键入口**：`ServerConfigSpec`、`RestrictedModelPolicy`、`ServerModelService`、[会话与授权总览](../architecture/model-management/sessions/overview.md)。

## 存储边界、派生物与持久化

### MN-05 精确来源、按需探块与异步持久化
- **为什么存在**：内容绑定固定使用实际来源与区域，完整内联文件打开时核对布局和精确总长，普通 payload 消费时校验；`converted` 坏读仅撤销原生产实例，旧校验 profile 由冷重建替换；远端按当前模型描述符查找所需块，同区域的内存接力与磁盘索引按精确存储表示键匹配以跨模型复用已有字节，下载与磁盘读取核对存储长度、适用解码长度和摘要（解压至多一次）；下载校验后先交付共享字节再另行排队写盘，任务终止仅移除自身登记。
- **删掉会炸什么**：迟到失败或写任务回调按 key 无条件移除会误撤同键的新重建对象或在途写，导致重复拉取/读取；未先校验再交付或发布索引会暴露半份或损坏数据。
- **可简化条件**：只有单进程且不允许同键重建、并发读取或异步落盘时，才能省去实例标识与独立登记；底层精确校验不可省。
- **关键入口**：`ContentStorageBinding`、`ConvertedObjectStore`、`RemoteModelStore`、`RenderTargetChunkPlan`、[精确读取](../architecture/model-management/storage/overview.md#用户来源与精确读取)、[Remote 落盘映射](../architecture/model-management/storage/overview.md#独立图片与提交资格)。

### MN-22 Cache 的受检路径边界
- **为什么存在**：缓存根固定到实际路径，每次按名操作复核逐段目录身份及类型；读取只解析一次最深父目录并以 `NOFOLLOW` 打开叶，再在已打开 channel 上核验长度与内容；预留与实际移动各做一次父链核验，失败清理按自有叶身份重新核验；目录核验结果仅留在当前同步操作内，跨提交门禁保存目录观察与暂存叶身份。
- **删掉会炸什么**：缓存目录内存在恶意或误建符号链接或并发目录替换时，可能导致越界读写或误删用户目录之外的文件。
- **可简化条件**：若缓存完全迁移到单一嵌入式数据库（不再使用散列文件目录）或运行在严格隔离沙箱内，可移除逐段路径守卫。
- **关键入口**：`DirectoryAccess`、`CacheDirectoryGuard`、`AtomicSharedCache`、[持久化实现](../architecture/model-management/storage/overview.md#固定区域与目录观察)。

### MN-24 CACHE 根连续保护与两池周期回收
- **为什么存在**：同根别名与同 JVM 多服务共用登记，通过 SQLite 接纳与持续 `SHARED` 锁保护活跃消费者；首扫合格后，每根写锁覆盖 native 接纳、独占回收（按 72 小时周期与启动 revision 回收 `converted` 与 `bake` 两池）、revision 条件提交与共享保护恢复；必要查询失败阻止两池回收，引用为 `UNKNOWN` 仍允许独立的 ABI 或适用 schema 清理理由；维护预约通过独立 DB 作业提交，宿主 tick 通过 lease 消费结果。
- **删掉会炸什么**：直接删除排他窗口或消费者登记会误删其他进程正在读取的派生物，或导致过期缓存无限膨胀。
- **可简化条件**：若缓存不再跨进程共享（每进程独立目录）或取消磁盘派生物缓存，可移除根级 SQLite 锁协调与跨进程回收。
- **关键入口**：`NativeCoordination`、`CacheRootCoordinator`、`CachePruner`、`CacheMaintenance`、[存储总览](../architecture/model-management/storage/overview.md#共享存储与清理)。

### MN-27 本地执行绑定与独立输入
- **为什么存在**：冻结声明、主体计划与用途（GUI 解释 vs FULL 静态 AOT、`main` vs `arm`）决定本地执行身份；GUI 与 FULL 共享未绑定动画块，默认动画按自身容器保留一份；FULL 按已验证容器、默认投影与冻结编译环境查找制品，消费动画时按结构位置绑定程序；客户端 `RegionalBakeStores` 按实际区域统一持有三类 Bake 缓存（`CacheRegion` 提供存储原语）；冷 FULL 核对自身 `MAIN` 声明，冷暖加载均核对有效字典，坏命中按内存对象与磁盘实例精确退休（每次准备最多冷建一次）；`AnimationStore` 统一持有绑定动画、controller、函数与程序，由保护 pin 守住存活期直至最后真实借用归还，真正结束时清理旧凭据、播放与待交付的本地 sync。
- **删掉会炸什么**：拆散绑定身份会导致 GUI/FULL 或不同主体计划错用 AOT 产物；去掉保护 pin 会在使用中提前释放后端资源或使兼容纹理切换误清私有执行态。
- **可简化条件**：若统一放弃 AOT 只走解释执行，或统一合并 GUI 与 FULL 执行模型，可砍掉双产物持久化、AOT 绑定计划与部分隔离表。
- **关键入口**：`AnimationStore`、`ExpressionBinding`、`AnimationInputStore`、`ExpressionArtifactStore`、`RegionalBakeStores`、[客户端资源总览](../architecture/model-management/client-resources/overview.md#动画资源所有权与退休)。

### MN-28 Typed 业务资源与短事务
- **为什么存在**。存储划分为 Catalog、PlayerData、Remote、Bake 四类 SQLite 业务对象，三个缓存库独立预留文件编号，各类由有界 `DatabaseWork` 串行操作与关闭。native 用 `epoch` 隔离不兼容结构、`revision` 限定兼容能力。Java 按共享提交资格归组，native 在同一事务内按绑定参数预算分片，复用有限种宽度的预编译语句。文件生成和刷盘留在事务外，批量移动中断可能留下无索引文件。
- **删掉会炸什么**：混淆错误类型会把数据库损坏当成普通 Missing；去掉串行边界和寿命封口会在关闭时并发访问已销毁句柄；把文件 I/O 放进长事务会锁死跨进程读写。
- **可简化条件**：若不再持久化多种本地索引或改用单文件 KV 存储，可合并四类业务对象与独立 `epoch` 协调。
- **关键入口**：`NativeCacheCatalog`、`NativePlayerData`、`NativeBakeIndex`、`DatabaseWork`、[存储总览](../architecture/model-management/storage/overview.md#数据库执行)。

### MN-29 UUID 偏好与恢复资格
- **为什么存在**：Local 与联机走同一恢复路径准备有效字典与初值，PlayerData 按 UUID 与完整发布身份定位 Roaming 作用域，按字段名合并和写入变更；Local 选模另将地址、ID 与纹理原子写入同一行（临时 intrinsic 不覆盖它），模型卡片读取同玩家与完整 `ModelId` 的纹理偏好并在核对可用纹理后决定是否沿用生产者；首次继承按 donor 规则原子首填且以显式空值阻断继承；当前选择 `clear` 退休旧生产者并先于后续新写入入 FIFO，历史 `clear` 仅提交存储；已开始恢复仍可写回原键，采用结果须匹配原会话与当前操作；Roaming 读取失败以临时空范围运行并保留原持久值。
- **删掉会炸什么**：跨服或快速切模时，迟到的异步偏好查询会把旧模型或旧连接的变量写回当前实体；查询失败若阻断运行会破坏可用性。
- **可简化条件**：若取消脚本变量持久化与 donor 继承，或改为同步小文件直读（仅单模型轻量数据时），可移除 `scope` 资格校验与异步恢复句柄。
- **关键入口**：`StorageQuery`、`PlayerPreferences`、`ClientSelectionOwner`、`PreferenceScope`、[偏好存储](../architecture/model-management/storage/preferences.md)、[选择总览](../architecture/model-management/selection/overview.md)。

### MN-30 偏好在途额度、覆盖与远端统计隔离
- **为什么存在**。高频偏好写入由主线程按条目数接纳进入有界 FIFO，同键可归并覆盖。读取、`clear` 与恢复截断归并并触发提前提交，同键完整替换与依赖它的增量分段。每段普通写入共享事务和失败结果，按实际 `CommitState` 结束或保留各键覆盖，禁止自动重放。未完成操作额度与未提交最新键覆盖独立，已结束失败占用过多时淘汰旧覆盖。远端 usage 在 `RemoteUsageBuffer` 合并真实消费时间戳，最多一批占用数据库执行域，避免统计拥塞耗尽玩家数据入口或执行配额。
- **删掉会炸什么**：直接同步写 SQLite 会卡主循环；无序异步写会导致旧值覆盖新值或 `clear` 被滞后写入复活；将远端统计与玩家主数据混用配额会让统计洪峰饿死偏好写入。
- **可简化条件**：若偏好仅在切模或退出世界时整块写盘一次（取消高频逐次落盘），可移除合并覆盖视图与完成前缀队列。
- **关键入口**：`StorageWriteBuffer`、`RemoteUsageBuffer`、`ModelStorageInfra`、[偏好存储](../architecture/model-management/storage/preferences.md#周期提交与关闭)、[远端使用](../architecture/model-management/storage/overview.md#remote-使用事件)。

## 客户端资源生命周期与调度

### MN-06 Ready 可达性、独立 lease 与 unused LRU
- **为什么存在**：已就绪的渲染目标需跨实体与页面安全复用；消费者显式归还 `lease`，最后一个消费者退出后由缓存执行按配置上限淘汰的 unused LRU，缓存仅撤自身引用（保留裸 target 的调用方仍可使用已发布对象）；最后强引用消失后，渲染线程注销基础映射一次（Minecraft 释放基础纹理，Oculus holder 释放其采用的 PBR 组件），共享 native 与动画准备在各自最后引用或借用结束时回收。
- **删掉会炸什么**：把多层回收合成一次物理关闭会立刻击穿其他合法持有并正在绘制的消费者；按对象地址或总 lease 数淘汰会造成误复用或活跃模型抖动重建。
- **可简化条件**：安全共享与容量上限属于硬需求，不可删除；具体 LRU 与最终回收组织方式可替换。
- **关键入口**：`ModelRenderTargetCache`、`ResourceLease`、`ModelRenderTarget`、`PublishedTextureBinding`、[四层回收](../architecture/model-management/client-resources/overview.md#引用撤销与物理关闭)。

### MN-07 Domain 有限工作与 owner-tick 提交
- **为什么存在**：Catalog、客户端与服务端 runtime 各自限制在途工作容量，计算 worker 不等待网络或宿主线程；集成服目录可由客户端 tick 推进，手动重载的预览缓存采用与命令回执留在发起服务端 tick（停服时由该服务端结束原回执）；客户端划出本地玩家专用 worker，由集中调度器负责任务迁移与排空，业务 owner 保留取消与终态权威。
- **删掉会炸什么**：后台大批量模型扫描或远端实体加载会饿死本地玩家准备，或让调度器演变成第二套失控的状态权威。
- **可简化条件**：专用 worker 与分队列调度可按实测吞吐收敛为更简单的优先级队列，但计算与主循环隔离不可取消。
- **关键入口**：`ClientResourceScheduler`、`ServerResourceRuntime`、`ClientModelRenderTargetManager`、[运行时总览](../architecture/runtime/overview.md#客户端资源调度)。

### MN-08 Required default 内存闭合与固定驻留
- **为什么存在**：启动期校验内置默认模型后直接在内存中构造常驻容器，客户端预先完成 FULL 与 GUI 全部可请求目标与纹理准备、服务端完成只读内容准备，再发布 required 槽位。
- **删掉会炸什么**：首次兜底回退变成可能失败或延迟的异步加载，导致实体丢失可靠基线；改写磁盘临时文件会重新引入清理与权限问题。
- **可简化条件**：默认模型立即可用属于可靠性基线，不可删除；若不再提供默认模型 GUI 预览，可省去默认模型的 GUI 槽位预备。
- **关键入口**：`BuiltinModelCatalog.generateDefault`、`ManagedContainer.openResidentDefault`、`ClientModelRenderTargetManager.startRequired`、[默认模型](../architecture/model-management/client-resources/default-model.md)。

### MN-17 独立 interest、精确 Flight 与离线升权
- **为什么存在**：消费者申请资源时即持有同一 `ResourceLease` 观察 Pending 及结束状态；在途共享匹配完整 `ReadyKey` 与 `workOwner`（区分区域、连接与固定输入）；`ONLINE` 可加入同键在途 `OFFLINE` 并在本地探测判定所需块缺失后直接续接在线补块；单消费者取消只归还自身 interest，最后退出撤销命中并取消底层工作，迟到独占产物由完成交接点关闭。
- **删掉会炸什么**：缺少精确 Flight 封口会让已取消任务的迟到产物污染缓存，或因消费者不再轮询而永久泄漏后台计算产物与容量额度。
- **可简化条件**：单次在途去重与迟到隔离是共享异步加载的最小集合；若取消离线升权与动态提权，可省去在线资格接力与调度迁移路径。
- **关键入口**：`ResourceLease`、`ModelRenderTargetCache`、`PreparedTargetCache`、`ModelContent.PreparationInputs`、[资源所有权](../architecture/model-management/client-resources/overview.md)。

### MN-18 Sample-ready 纹理发布与 host ownership 移交
- **为什么存在**：worker 线程只产出解码后的候选纹理；渲染线程登记基础映射，并在启动时启用 Oculus 联动的客户端核对 holder 已采用每个所选组件后才发布 Ready；发布失败时由宿主归还已采用组件、候选归还其余组件。
- **删掉会炸什么**：半初始化或尚未上传 GPU 的纹理暴露给渲染器导致黑模或崩溃；双方混用释放权造成纹理泄漏或双重释放。
- **可简化条件**：宿主线程纹理注册、按启动能力选择组件与失败不污染旧表现属于硬边界，不可删除。
- **关键入口**：`HostTexturePublisher.publish`、`PublishedTextureBinding.close`、`ModelRenderTargetCache.finishSuccess`、[资源所有权](../architecture/model-management/client-resources/overview.md#ready-与宿主交接)。

### MN-19 Ordinary publication 的延后 admission
- **为什么存在**：将 worker 完成的普通资源按本地玩家与后台分队列暂存，渲染 owner 每 tick 在固定条数预算内执行宿主纹理上传与发布（过期、失败与成功项均计入预算），避免突发上传集中卡死单帧。
- **删掉会炸什么**：大量远端模型同时完成解码会在同一帧集中触发 GPU 上传导致严重掉帧；只计成功项会让失败突发绕过限流。
- **可简化条件**：实测突发上传耗时后，若上游并发已足够收敛或宿主上传耗时可忽略，可合并分队列或取消延后缓冲层（保留 `MN-18`）。
- **关键入口**：`ModelRenderTargetCache`、[运行时总览](../architecture/runtime/overview.md#客户端资源调度)。

### MN-20 Exact 失败记忆与显式重试资格
- **为什么存在**：失败的 Flight 立即退出在途表，改由 `EntityModelBinding` 按精确请求/内容记录安装与运行失败（当前世界普通安装的不可恢复求值故障在本体操作交还时分类降级，失败记忆仍限于精确请求）、`ModelFailureRegistry` 按内容/阶段/资源记录懒加载读取失败，仅在明确条件变化（如重载、授权变更、显式重选）时恢复重试资格。
- **删掉会炸什么**：缺少失败记忆会在每帧/每 tick 无限重试坏模型造成 CPU/网络风暴；失败键过粗则会把已修复的新内容一并拦死。
- **可简化条件**：避免重复撞墙属于硬需求；若统一收口为单一维度的失败表（放弃细粒度阶段区分），可减少部分状态同步。
- **关键入口**：`EntityModelBinding.synchronize`、`ModelFailureRegistry`、`ClientModelRenderTargetManager.resourceFailures`、[会话与恢复资格](../architecture/model-management/sessions/overview.md#失败与恢复资格)。

### MN-25 target 首块准入、精确渐进取得与 PCM/checkpoint 保留
- **为什么存在**：同一 target 的不同纹理共享音频首块（`Common`）批量读取与前缀校验；实际播放按精确 chunk 索引渐进拉取尾块并在热命中时复核授权；统一缓存按原子形态保存完整 PCM 或“首块 PCM + checkpoint”，配合 receipt、TTL/LRU 与活跃预算计价（关联 `AN-20`、`NR-14`）。
- **删掉会炸什么**：去掉热命中授权复核会允许越权播放；把活跃 decoder 放进共享缓存会串扰播放时间线；漏算 checkpoint 内存会击穿音频预算。
- **可简化条件**：若取消首块预解与渐进续播（改为播放时全量解码或仅缓存完整 PCM），可移除前缀形态、checkpoint 计价与双域引用交接。
- **关键入口**：`TargetSoundResources`、`VerifiedChunkAccess`、`AudioRetentionCache`、`AudioRuntimeCapacity`、[音频总览](../architecture/model-management/audio/overview.md#pcm-保留与工作集)。

### MN-32 启动目标汇合与一次性交接
- **为什么存在**：首次 tick 无玩家期间固定运行模式与账户，汇合 UUID 偏好查询与本地 Catalog 发布后执行一次离线 FULL 预热并持短期 lease；等待输入时进世界即结束，Pending 可一次性转给首个兼容且同账户的 `LOCAL` 会话复用原 `workOwner`，Ready 则归还预热 lease 走普通保留，远端或再次换连隔离在途工作。
- **删掉会炸什么**：去掉汇合会漏掉先到的目录或偏好输入；略去交接身份会让不同世界误接旧准备；去掉一次性边界会在目录重载时反复触发无意义预热。
- **可简化条件**：启动预热是纯可选性能优化；若实测首次进服冷启动收益不明显，可直接整体删除 `StartupModelWarmup`。
- **关键入口**：`StartupModelWarmup`、`ClientModelService`、[运行时总览](../architecture/runtime/overview.md#启动模型一次性预热)。

## 选择状态与网络传输

### MN-10 选择操作与实体安装
- **为什么存在**：`ClientSelectionOwner` 在 Local 按已保存 ID 与地址恢复本人选择、联机按当前服务端指派接续 producer，两条路径均直接从 Manifest 与默认源准备有效 `MAIN` 字典和初值（移除对 FULL 的前置依赖）并在写窗口提交；`ClientDemandCoordinator` 只维护页面与实体使用意图，`EntityModelDemand` 派生候选并由世界 tick 推进，首次或到期本体更新才领取 Ready 并在独占安装窗口按已接收操作交付。受连接许可约束的安装按实际 holder 与当前请求登记（`ACTIVE` 本人与 `DECLINE` 服务端指派共用索引，`DECLINE` 本人保留本地选择），实体在安全窗口退役旧安装；轮盘选项及动画事件保留来源实体与安装操作，复核后更新上报基线。
- **删掉会炸什么**：Pending 或失败期间丢失旧模型画面、迟到候选覆盖新选择，或同值重选未重置私有动画执行态。
- **可简化条件**：保留“失败/加载期维持旧表现”就必须分离 desired 与 installed；Manifest 字典已解除对 FULL 的前置依赖，候选与重试封装可随需求规则继续简化。
- **关键入口**：`ClientSelectionOwner`、`ClientDemandCoordinator`、`EntityModelDemand`、`EntityModelBinding`、[选择反馈](../architecture/model-management/selection/overview.md#选择反馈)。

### MN-33 轮盘确认与实际选择提交

[重置](../architecture/model-management/selection/overview.md)允许点击后关页，提交时仍须核对原安装和选择。只看模型名无法区分同值重装，只看操作号又会漏掉兼容换纹理。保留点击时的选择对象才能拒绝这两种过期意图。只有确认和提交处于同一不可重入的写窗口时才可合并检查。

完整选择让已在追踪的观察者也有重装机会。同步字典以外的本地值仍不随包发送，不能用数值相等判断是否重启。

### MN-11 精确会话、业务资格与迟到隔离
- **为什么存在**：客户端以 `ClientSessionScope` 绑定精确 `Connection`，直接换连先同步退休旧会话的入站、激活、选择、需求、传输与活动播放，延迟登出与入站按原连接过滤，未采用独占结果由原交接点收尾；业务资格在 Hello 的 `ACCEPT` 传输提交后建立；目录失败仅关闭激活、传输与管理补图而不中断玩家状态与控制；发布和传输分别维护连接内序号（成员与预览观察归 `MN-02`）。
- **删掉会炸什么**：切服重连时会串服或将旧连接迟到回调接入新会话；开发期协议不兼容会被误接纳；合并业务与目录资格会让单次目录失败中断正常状态同步。
- **可简化条件**：连接身份隔离与局部失败边界直接来自产品约束，不可删除。
- **关键入口**：`ClientModelService`、`ClientSessionScope`、`ClientConnectionProtocol`、`ServerModelService`、[传输与会话](../architecture/network/overview.md#连接业务资格与撤销)。

### MN-12 Typed admission 与业务局部 assembly
- **为什么存在**：metadata、模型主目标分块、弱关联预览图、管理查询与补图上传拥有不同的自然键、权限门禁、范围覆盖检查与结束语义（如预览图无 hash、动态 final range 与 `ABSENT` 语义），因此按类型建立独立传输负责方并在取数据源前完成整份 descriptor 校验。
- **删掉会炸什么**：跳过类型校验会接受半份、越权或错配数据；强行给独立预览图套用 hash 校验会制造虚假的版本权威。
- **可简化条件**：若移除管理补图上传或独立预览图传输，可整体裁掉对应 `QueryChild`/`UploadChild` 与弱关联分支；主分片校验不可省。
- **关键入口**：`ServerAssetTransfers`、`ClientAssetTransfer`、`RenderTargetChunkPlan`、[资产传输](../architecture/network/overview.md#帧准入与类型化交付)。

### MN-13 仅超帧 action 的顺序 children
- **为什么存在**：为将物理网络帧严格控制在 30 KiB 预算内，仅当完整 descriptor 超出单帧预算时，才由父动作按顺序启动有限子传输并汇总结果；取消父动作只阻止未启动子项，不回滚已提交精确缓存。
- **删掉会炸什么**：去掉父汇总会丢失完整动作终态；所有请求一律逐项拆包会成倍增加传输 ID 与控制帧开销。
- **可简化条件**：若宿主传输层放宽单包帧预算且实测常见 descriptor 均不超限，可大幅缩小触发面，但极大模型仍需分片兜底。
- **关键入口**：`ClientAssetTransfer.MetadataAction`、`ClientAssetTransfer.ModelAction`、[网络总览](../architecture/network/overview.md#超帧动作与子传输)。

### MN-14 单一 accepted dispatch 与 range capability
- **为什么存在**：以入队（enqueue）作为数据源所有权交接点，由全局发送 worker 统一托管玩家 FIFO、发送游标、限速背压、重试与释放，仅在当前游标处构造有界网络帧，并通过 `RangePacket` 三类 capability 统一包装字节数组、共享字节 lease 与文件区间。连接有待发目录、许可或追踪快照时在 FIFO 保留一个名额，容量恢复后按最后一次完整入队的视图组包；`ACTIVE` 合并结果超限时，已验证相邻提交可逐次发布的目录按容量分批推进并独立前移基线（按当前地址依赖分组、保留未变成员避免临时清空），序列永久失败时封口依赖该视图的队列。
- **删掉会炸什么**：提前构造全部帧会撑爆服务端内存；多处推进游标或关闭数据源会导致重复发包、漏发范围或双重释放；背压恢复不按最新完整视图重打包会丢失目录或追踪状态。
- **可简化条件**：统一发送背压与有界构造对大文件分发是必需的；若取消反向图片上传，可移除客户端 tick 侧反向上传游标。
- **关键入口**：`RangePacket`、`ResourceDispatchWorker`、`ModelSessionDelivery`、`ServerAssetTransfers.submit`、[网络总览](../architecture/network/overview.md#传输接管与发送终态)。

### MN-16 当前选择、追踪发送与安装等待
- **为什么存在**：服务端 capability 独占已提交选择，session 保存连接资格与请求序号；目录发布只更新恢复输入，玩家与非玩家在各自实体 tick 按已保存 ID 与地址恢复；普通玩家指派先提交零 intent 外观再以 ID 9 通知观察者、ID 19 通知本人，仅与当前权威外观一致的回应可接续 producer。当前目录或许可全部入队后，连接轮流补送本人处置（固定决定时的实例与已见请求序号，本人实例随登录和 respawn 前进，接收端先核对实例再比对序号）与追踪快照（从当前配对重读整值，每个配对仅留一项待发责任；非玩家配对随宿主生成/退场开关使过期 ID 26/27 失效）。远端安装前通过有界等待队列（每选择 64 / 每连接 4096 条）按序暂存 delta 与 `sync`（delta 段只写自身字段以免抹掉 `sync` 副作用），接回单实体任务即可执行本体 replay，连接额度与载具投影在全部读者交还后提交。
- **删掉会炸什么**：去掉安装等待队列会在切模加载窗口丢弃已到达的 `sync` 事件，或让后续状态覆盖前一次 `sync` 应观察的字段值；不核对本人实例会在重生/重连交错时误用旧请求序号。
- **可简化条件**：若产品允许远端加载期间直接丢弃 `sync` 瞬时事件且无需保序，可删除 `PendingRemoteReplay` 暂存队列。
- **关键入口**：`ModelInfoCapability`、`EntityModelInfoCapability`、`PlayerStateHandler`、`ModelSessionDelivery`、`ClientPlayerStateOwner`、`PendingRemoteReplay`、[玩家状态同步](../architecture/network/player-state.md)。

### MN-26 ConfigAction shared semantics 与三端门禁
- **为什么存在**：`ConfigAction` 由已校验模型内容、目标、有效配置与事件契约派生跨端共享语义，服务端重建并授权，接收端复核后路由到本地 handler；`ysm.sync` 则轻量化按当前选择与有界参数转发，不携带摘要且远端仅交付已安装匹配 handler。
- **删掉会炸什么**：服务端不复算共享语义会让客户端绕过配置授权伪造动作；接收端不复核会在模型未同步或切模期间错触发错误 handler。
- **可简化条件**：只要服务端仍负责授权 `ConfigAction`，三端语义一致性校验不可省略。
- **关键入口**：`SharedExpressionSemantics`、`ExpressionProtocol`、`ControlHandler`、`ClientPlayerStateHandler`、[Protocol V1](../standards/protocol-v1/README.md#expression-action-与本地求值)。

## 待确认问题

### 存储吞吐与换代冷启动成本
- **缺少代表性实测指标**：SQLite 连接打开与复用（`MN-28`）、随模型和规则规模增长的目录授权分类开销（`MN-31`）、缺少合法内存初值时偏好恢复的尾延迟，以及远端并发补块与异步落盘的写放大、在途接力命中率、启动预热在真实页面或世界切换中的收益，均缺乏代表性主循环实测。
- **独占写盘与 epoch 换代代价**：`MN-05`/`MN-28` 以“先写完整文件、再短事务提交索引”替代同 key 文件锁，并发写会允许重复生产与孤儿文件，`converted` 清理职责（`MN-24`）与远端磁盘预算各自独立；业务 `epoch` 换代会触发索引冷启动并遗留旧版本目录文件，当前不会在新索引建立时顺带清理。

### 实机多端与异常组合边界
- 真实 Forge 联机下的跨选择迟到消息、跨 UUID/跨世界偏好恢复、清除重选失败以及非 Windows 平台（Android/macOS）断电恢复表现尚未形成实机基线，改动 `MN-11`/`MN-16`/`MN-29`/`MN-30` 时需补齐对应验证。
