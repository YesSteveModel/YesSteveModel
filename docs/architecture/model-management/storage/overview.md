# 模型存储

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

提供受检只读文件访问、固定区域缓存索引与原子持久提交：事务外生成，staging 原子发布，SQLite 短事务提交索引。`model.storage` 独立于目录、资源、表达式编译、客户端与网络；来源证明归目录层，区域 Bake 归客户端资源层。下级：[派生物](derived-artifacts.md#seam-contract)、[玩家偏好](preferences.md#seam-contract)。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 用户来源精确读取阶段 | [用户来源与精确读取](#用户来源与精确读取) |
| 精确缓存、可选持久与共享清理 | [精确缓存与持久工作](#精确缓存与持久工作) |
| 独立预览图与管理补图提交 | [独立图片与提交资格](#独立图片与提交资格) |
| 有界数据库执行与 native 关闭 | [数据库执行](#数据库执行) |
| UUID 偏好、首次继承与周期提交 | [玩家偏好与周期提交](preferences.md#seam-contract) |

导出见[资产管线](../../asset-pipeline/overview.md#导出批次与提交)。

### 共同规则

适用范围：前三个契约共享固定区域与目录观察；数据库执行共享固定区域；持久替换与坏读适用于精确缓存及独立图片。细化[身份与来源](../overview.md#身份与来源)；依据[来源只读](../../../product-decisions/decisions/artifact-storage.md#dduser-model-sources-are-readonly)、[精确内容提交](../../../product-decisions/decisions/catalog-publication.md#bccache-publishes-only-verified-exact-content)。

#### 固定区域与目录观察

启动一次性探测并冻结目录布局，全局 DATA 与 CACHE 同启同停，运行期不换根（[平台目录政策](../../../product-decisions/decisions/platform-baselines.md#bcglobal-model-directory-selection)）：

| 条件 | DATA | CACHE |
|---|---|---|
| 已设置 `YSM_HOME` | 变量指向的绝对目录 | DATA 下的 `cache` |
| Windows | `LOCALAPPDATA/ysm` | DATA 下的 `cache` |
| Linux | `XDG_DATA_HOME/ysm` | `XDG_CACHE_HOME/ysm/cache` |
| Android 第一候选 | `HOME/ysm` | DATA 下的 `cache` |
| Android 第二候选 | `gameDir/../../ysm`，父目录名应为 `.minecraft` | DATA 下的 `cache` |
| macOS 用户域 | `NSApplicationSupportDirectory` 查询结果下的 `ysm` | `NSCachesDirectory` 查询结果下的 `ysm/cache` |

探测边界：设置 `YSM_HOME` 后即为唯一候选；候选逻辑与真实路径须在游戏工作目录外（含尾段与符号链接/junction）；Linux 须同时提供绝对路径的 `XDG_DATA_HOME` 与 `XDG_CACHE_HOME`；Android 仅首候选失败后试第二候选；macOS 仅独立 CACHE 查询无结果时合并；全局 DATA 入口为 `model`、偏好库位于 `data`；独占随机探针读写删任一失败即整组停用，不覆写既有文件/不修断链。

全局来源与纯远端走启用的全局 CACHE，实例来源与 builtin 走实例 CACHE（全局停用落实例，已绑定不跨区）。按名打开/创建/移动/删除各复核目录观察（固定根、祖先链、类型、真实路径与 `fileKey`，仅同步内有效，依赖[目录稳定](../../../product-decisions/decisions/artifact-storage.md#bccache-maintenance-does-not-own-sources)）；只读仅解最深父目录真实路径，以 `READ + NOFOLLOW_LINKS` 开叶。

```mermaid
flowchart LR
    Accepted["接纳：实际来源 + 固定区域"] --> Read["同一文件对象读取与校验"]
    Read --> Memory["有效内存结果"]
    Memory --> Stage["owner 复核目录并持有 staging channel"]
    Stage --> Validate["完整校验"]
    Validate --> Gate["必要的原会话与成员提交资格"]
    Gate --> Commit["原子替换"]
    Commit --> Invalidate["对应区域缓存失效"]
    Commit --> Notify["尽力通知；失败不回滚"]
```

#### 持久替换与坏读

事务外生成校验，staging（`s/`）原子发布后 SQLite 短事务更新索引；同键许并发重复生产由短事务定最终索引（不用 JVM key 锁或 `FileLock`）。失败不覆旧文件；坏读不删物理文件，`converted` 坏读仅按原 token 撤复用资格，物理删归共享清理。

### 用户来源与精确读取

**前置条件与输入**

绑已接纳 capability、实际文件与独立 expected，不按路径合并；读写前后核长，逐 payload 验摘要。

**结果与保证**

直接打开内联容器时从文件校验 preamble、metadata（含 preview）、chunk table 与精确总长，普通 payload 在消费时校验。转换产物从已发布文件回读 metadata，核对模型身份及发布时记录的 prefix 摘要，防止相同 CID 和长度掩盖签名等字节变化。两条路径都不在 SQLite 保存 metadata 副本。远端分验 preamble、连续 metadata prefix 与外置 chunk（[容器规范](../../../standards/asset-container.md#模型目录准入-profile)）。

**所有权与时序**

**`ChannelReadPhase` 只读关闭边界**：封装单次只读 channel，I/O 锁串行 `seek → read → validate`，生命周期锁护接纳与借用计数；封口不阻塞等活动 I/O，末借用归还关（无借用/构造败立关）。写入、staging 校验、索引锁与登记锁不进读取阶段，同路径 atomic commit 前先结读取阶段；`readPayloads` 去重返完整 `SharedBuffer` 不交半成品；长期对象不留空闲 channel。

**失败与拒收**

**单向失效边界**：接纳建独立读取实例，访问/校验错单向撤销该实例后续资格（已开始且验成者有效，新实例不继承旧错，不回写原件）；动画读败由批次 owner 结当阶段，fallback 与健康动画开新阶段续跑；取消/中断/关错/OOM 原样传播。

### 精确缓存与持久工作

**前置条件与输入**

#### 精确身份与原子提交

远端 metadata 精确匹配 publication 二元组，`hash:` 本地替代须来源证明，命名精确匹配；`PREAMBLE`+`Manifest` 连续校验并原子提交（[Manifest prefix](../../../standards/model-schema/manifest-and-identity.md#exact-tuple-与-representation-激活)）。

**结果与保证**

按[持久替换与坏读](#持久替换与坏读)原子提交，内存与磁盘独立交付；提交/取消/关闭共用 effect gate，atomic move 成即锁胜，后续清理错不改判。

**所有权与时序**

`DerivedStorageWork` 单后台 worker 异步持久化（空退按需启），满拒不转所有权不撤内存结果。`RemoteModelStore` 按 `(hash, encoding, size, decodeSize)` 查 `inFlightWrites` 接力与索引：未命中 `Missing`，截断/校验错 `Failed(CONTENT)`。

同一远端目标先按精确块键去重并查内存接力，剩余键按页查询索引。每页提交前检查请求取消与会话关闭，已进入的同步查询可以完成。一次传输的块全部校验通过后，每页最多 64 块共用一个派生作业。作业只保留编码数据，解码结果可随接力条目淘汰而释放。仅已接纳且尚未结束的作业可登记接力，队列满时保留已有接力。

各文件在门禁外完成写入和刷盘，进入同一根读锁与提交门禁后逐个原子移动，全部移动成功才用一个事务发布索引。中途失败可能留下完整但无索引的文件。独立提交资格的图片、元数据和 Bake 产物各自结算。

#### Remote 使用事件

接收者采用远端目标、展示图或音频后按区域、`ContainerId` 与 UTC 秒打点。`RemoteUsageBuffer` 独立于偏好缓冲，按键合并最大值，满可丢弃。同时至多一批在 `DatabaseWork` 执行，最多 64 个键共用一次 JNI 写入和一个事务，SQLite 按键保留最大时间戳。整批数据库事件归首项的跟踪上下文。

#### 共享存储与清理

- **文件池与 ID/Token**。每个缓存库独占一代目录。Catalog 管理 `converted/`、`preview/`，Remote 管理 `metadata/`、`chunk/`、`preview/`，Bake 管理 `objects/`。各池的 `s/` 用于 staging。跨进程协调仍由根级 `f/admission.sqlite` 和 `f/consumers.sqlite` 负责。实例 UUID 限定迟到操作的作用对象。
- **`CacheRootCoordinator` 锁序**：普通步骤共用实际根公平读锁，覆盖查索引/建 staging 至登记 `(pool, fileId, token)`（至 JVM 结束）；缓存 channel 接借用后开返即放读锁，延迟重开重经门禁；发布依次进根读锁 → 提交门禁 → DB 作业。写锁覆盖 native 独占、维护与共享保护恢复，恢复败先封根再放写锁。多根不同时持 admission 锁。
- **清理与预约**。每根首扫收尾至多试一次，要求全源完成提交且无日期或满 72 h 到期，UTC 回拨不提前，reload 不触发。独占窗口必要库均 existing-only 打开，任缺或批次出错则放弃本轮。回收 `converted` 和 `bake` 时先按页原子撤销旧 token 对应的复用资格，任一 token 过期则整页拒绝。逐个受检删除文件成功后才整页清除归属。部分删除失败时整页保留归属，不推进日期，供下次清理。`prune-next [all]` 同事务清日期并推 revision，全局根仅接纳 `all` 后追加回收其他 schema。

**失败与拒收**

显式关闭序：封新工作 → 依次结 Catalog、运行时、派生工作、写缓冲、数据库与同步借用 → 退根登记（JVM 退出靠原子发布与短事务保合法）。

### 独立图片与提交资格

**边界与权威**

经 `ContainerId` 弱关联。声明内嵌图走容器/精确块/回包，败即报错；未声明才探独立缓存，坏独立图按未命中（[普通预览回包](../../../standards/protocol-v1/README.md#普通预览回包)）。

**前置条件与输入**

`ContainerId` 只决定查哪条记录。索引将独立图片编码字节的 BLAKE3-256 摘要与 file ID、实例 UUID 一起提交。展示与服务端转发都校验读出的同一份有界字节，摘要不符按未命中处理，保留原文件。服务端转发不解码，客户端接纳与管理端探测、上传仍需完整媒体校验。发布前逐字节核对 staging 副本。

**结果与保证**

`accept` 落盘败仍交内存图；管理 `commit` 仅持久替换成算完成。备好 staging 后进 `ServerModelSession.Effect` 门禁复核原成员资格并执行 atomic move 与索引提交。

**所有权与时序**

成员移除重加、换表示、取消或封口立撤资格。**锁序不变量**：`commit` 退出 effect gate 后、返回调用方前，再获运行时锁通知 `ServerResourceRuntime` 撤区域保留（仅内存交付不通知），运行时不在持锁期回调 storage/session（[图片失效](../server-resources/overview.md#图片失效与旧请求)）。reload 使旧独立图版本失效。

### 数据库执行

**边界与权威**

Java 管区域、业务键、资格与原子发布；native 私有持 SQL、schema、连接与短事务，不露 SQL/游标/原始错误码。

| 业务角色 | 文件路径 | Epoch | Rev | 日志模式 |
|---|---|---|---|---|
| `PlayerData` | `<DATA/data\|gameDir/ysm>/preferences-c4.sqlite` | 4 | 3 | WAL |
| `Catalog` / `Remote` | `f/{catalog,remote}-c1/index.sqlite` | 1 | 1 | WAL |
| `Bake` | `f/bake-c1/index.sqlite` | 1 | 1 | DELETE（只读不改目录） |

**前置条件与输入**

native `DatabaseFile` 按角色和独立 epoch 生成缓存目录名，Java 通过 JNI 取得同一相对目录。换代保留旧目录，不迁入旧数据。仅升级 ABI revision 时继续使用原目录。

每个 `index.sqlite` 内的 `allocator` 表为所属文件池共用一条单调 `uint64` 序列。Java 每次耗尽本库的预留编号后，才用短事务领取至多 64 个编号。跨过 SQLite 有符号整数边界时分批领取，跳过尚有对象归属的编号。未使用的预留编号允许形成空洞。文件名仍为 16 位小写十六进制。库重建后已占用的 staging 或成品名会被跳过，发布前发现同名成品则拒绝覆盖。不同库可以分配相同编号，物理路径按库隔离。

来源索引只保存源内容摘要，诊断按序号分行。目录扫描按根分组，首次需要转换候选时批量查询来源及其诊断，退出根读锁前登记命中文件。新转换的对象、来源和诊断在同一事务中提交，最晚在交付给目录消费者前完成。索引发布失败仍可采用已验证的模型，但该根的引用观察不完整，不能授权启动清理。

**Java ↔ native SQLite 协议**：native 拒内部符号链接/非普通文件，`PRAGMA application_id` 验角色、`storage_meta.compatibility_epoch` 验 epoch、`PRAGMA user_version` 验 revision。仅本次新建空文件许写事务建表初始化；低 rev 拒，同 epoch 高 rev 开已知能力留未知扩展，败则原文件不动。索引位置列 SQLite `INTEGER`，Java/JNI `long` 按无符号 `uint64` 位模式传递。统一 `synchronous=NORMAL`。

**结果与保证**

批量请求最多携带 64 个业务项。native 根据 SQLite 连接的绑定参数上限把集合语句拆为有限几种宽度，每条最多 256 行，避免每种尾数都驻留一条预编译语句。字段和诊断可跨分片，事务边界由业务请求决定。按位置返回的批量查询保留请求顺序、重复键和缺失位置。

批量写入在事务内核对实际变更行数。删除来源引用允许目标已消失，或远端引用已指向另一份内容。删除行数不足时按原条件复查，若仍有匹配项则整批回滚。多个来源可共用一个转换产物，因此撤销复用资格时须确认所有来源都已解除关联，才能删除文件。

`StorageResult` 分 `FOUND`/`MISSING`/`COMMITTED`/`REJECTED`/`FAILED`/`CANCELLED`，故障不伪装 `MISSING`。跨 JNI 枚举的编号由 `storage.proto` 定义。仅 Java 归并使用的 `SUPERSEDED` 不上协议。每个 JNI 数据库句柄分别持有请求区与回复区。Java 在同一同步窗口内用 Quickbuf 写入请求区，传递本次有效长度，并将借用的 `StorageReply` 解码为独立值。请求视图可复用到扩容或关闭，回复视图只在下一次操作或关闭前有效。请求编码失败时业务调用尚未执行。回复编码或解码失败时，从同一 DB 句柄取回事先记录的事务状态。交付出错时抛出 `StorageDeliveryException` 沿用已取得提交/回滚/未知态，禁自动重放。**观察回调 JNI 寿命**：仅当前 JNI 调用期有效，不占 SQLite busy 预算。

**所有权与时序**

`DatabaseWork` 单后台 worker 串行有界作业（满拒、空退、连接留至 owner 关），持 `NativeCancellation`。缓存作业接根登记借用于发布前归还；同步取消等作业返防越界。`NativeCoordination` 升 `EXCLUSIVE` 放 admission 锁前必先恢复 `SHARED`（不受取消阻断）。

**失败与拒收**

无法恢复干净态或路径校验错即封库；工作域结返 `CLOSED`。

**证据与依赖**

测试见 `NativeStorageIntegrationTest`、`DatabaseWorkTest`、`SharedStorageProcessTest`、`storage_test.cc`；边界见[支持状态](../../../status/support-and-verification.md)。

## 设计取舍

Native 封装 SQLite 与协调锁防散落；按 `epoch` 隔离与原位初始化以冷索引换跨版本互不污染；Java 标准库路径复核换跨平台一致（前提单次访问期目录稳定）。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ProcessAssetPaths` / `CacheRootCoordinator` | 路径冻结、受检目录观察与实际根公平读锁 / 独占写锁 |
| `ChannelReadPhase` / `AtomicSharedCache` | 只读串行 I/O 与延迟关闭；staging 预留与 atomic move |
| `ModelStorageInfra` / `DatabaseWork` / `DerivedStorageWork` | 单 worker 数据库域与派生持久化域 |
| `NativeCache{Catalog,Remote}` / `NativeBakeIndex` / `NativePlayerData` | 四类业务库 JNI 门面与 `NativeCoordination` |
| `ConvertedSourceIndexStore` / `RemoteModelStore` / `PreviewStore` / `CachePruner` | 精确索引、远端接力、预览提交与独占清理 |
