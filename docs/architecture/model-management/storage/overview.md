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

探测边界：设 `YSM_HOME` 即为唯一候选；候选逻辑与真实路径须在游戏工作目录外（含尾段与符号链接/junction）；Linux 须同时提供绝对路径的 `XDG_DATA_HOME` 与 `XDG_CACHE_HOME`；Android 首候选败才试第二候选；macOS 仅独立 CACHE 无结果时合并；全局 DATA 入口为 `model`、偏好库位于 `data`；独占随机探针读写删任一败即整组停用，不覆写既有文件不修断链。

全局来源与纯远端走启用全局 CACHE，实例来源与 builtin 走实例 CACHE（全局停用落实例，已绑定不跨区）。按名打开、创建、移动与删除各复核目录观察（固定根、祖先链、类型、真实路径与 `fileKey`，仅同步内有效，依赖[目录稳定](../../../product-decisions/decisions/artifact-storage.md#bccache-maintenance-does-not-own-sources)）；只读仅解最深父目录真实路径，以 `READ + NOFOLLOW_LINKS` 开叶。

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

事务外生成校验，staging（`s/`）原子发布后 SQLite 短事务更新索引；同键许并发重复生产由短事务定最终索引（无 JVM key 锁或 `FileLock`）。失败不覆旧文件；坏读不删物理文件，`converted` 坏读仅按原 token 撤复用资格，物理删归共享清理。

### 用户来源与精确读取

**前置条件与输入**

绑已接纳 capability、实际文件与独立 expected，不按路径合并；读写前后核长，逐 payload 验摘要。

**结果与保证**

内联容器从文件验 preamble、metadata（含 preview）、chunk table 与精确总长，payload 消费时验；转换产物从已发布文件回读 metadata 并核身份与发布 prefix 摘要（均不在 SQLite 存 metadata 副本）；远端分验 preamble、连续 metadata prefix 与外置 chunk（[容器规范](../../../standards/asset-container.md#模型目录准入-profile)）。

**所有权与时序**

**`ChannelReadPhase` 只读关闭边界**：封装单次只读 channel，I/O 锁串行 `seek → read → validate`，生命周期锁护接纳与借用计数；封口不阻塞等活动 I/O，末借用归还关（无借用或构造败立关）。写、staging 校验、索引锁与登记锁不进读阶段，同路径 atomic commit 前先结读阶段；`readPayloads` 去重返完整 `SharedBuffer`，长期对象不留空闲 channel。

**失败与拒收**

**单向失效边界**：接纳建独立读取实例，访问或校验错单向撤该实例后续资格（已开始且验成者有效，新实例不继承旧错，不回写原件）；动画读败由批次 owner 结当阶段，fallback 与健康动画开新阶段续跑；取消、中断、关错与 OOM 原样传播。

### 精确缓存与持久工作

**前置条件与输入**

#### 精确身份与原子提交

远端 metadata 精确匹配 publication 二元组，`hash:` 本地替代须来源证明，命名精确匹配；`PREAMBLE`+`Manifest` 连续校验并原子提交（[Manifest prefix](../../../standards/model-schema/manifest-and-identity.md#exact-tuple-与-representation-激活)）。

**结果与保证**

按[持久替换与坏读](#持久替换与坏读)原子提交，内存与磁盘独立交付；提交、取消与关闭共用 effect gate，atomic move 成即锁胜，后续清理错不改判。

**所有权与时序**

`DerivedStorageWork` 单 worker 异步落盘（满拒不转所有权不撤内存结果）。`RemoteModelStore` 按 `(hash, encoding, size, decodeSize)` 查 `inFlightWrites` 接力与分页索引（截断或校验错 `Failed(CONTENT)`）；整批过检块分批写盘并在门禁外刷盘，进同一根读锁与提交门禁逐个原子移动后单事务发布索引（作业仅留编码字节，中途失败可留无索引成品）。

#### Remote 使用事件

接收者采用远端目标、展示图或音频后按 `(区域, ContainerId, UTC 秒)` 打点至独立 `RemoteUsageBuffer`（按键并最大值，满可丢）；`DatabaseWork` 至多并发一批单事务写库保留最大时间戳。

#### 共享存储与清理

- **文件池与 ID/Token**：各缓存库独占一代目录（Catalog：`converted/`、`preview/`；Remote：`metadata/`、`chunk/`、`preview/`；Bake：`objects/`；各池 `s/` 为 staging）；跨进程协调由根级 `f/admission.sqlite` 与 `f/consumers.sqlite` 负责，实例 UUID 限定迟到操作对象。
- **`CacheRootCoordinator` 锁序**：普通步骤持实际根公平读锁，覆盖查索引或建 staging 至登记 `(pool, fileId, token)`（至 JVM 退出）；缓存 channel 接借用后开返即放读锁，延迟重开重经门禁；发布序为**根读锁 → 提交门禁 → DB 作业**。写锁覆盖 native 独占、维护与共享保护恢复（恢复败先封根再放写锁）；多根不同时持 admission 锁。
- **清理与预约**：每根首扫收尾至多试一次（全源提交且无日期或满 72 h，UTC 回拨不提前，reload 不触）。独占窗口必要库均 existing-only 打开，任缺或出错即放弃。回收 `converted`/`bake` 按页原子撤旧 token 复用资格（任一过期整页拒），受检删全页文件成功再清归属（部分败留归属不推日期）。`prune-next [all]` 同事务清日期推 revision，全局根仅接纳 `all` 后追收他 schema。[特效阶段源码](derived-artifacts.md#特效阶段源码)沿用活跃消费者保护，仅实例根下类别、版本、哨兵、绑定与用途全匹配的公共内建分区免无来源回收（已替换旧副本按退役态清理）。

**失败与拒收**

显式关闭序：封新工作 → 依次结 Catalog、运行时、派生工作、写缓冲、数据库与同步借用 → 退根登记（JVM 退出靠原子发布与短事务保合法）。

### 独立图片与提交资格

**边界与权威**

经 `ContainerId` 弱关联：声明内嵌图走容器、精确块或回包（败即报错），未声明才探独立缓存（坏独立图按未命中，[普通预览回包](../../../standards/protocol-v1/README.md#普通预览回包)）。

**前置条件与输入**

索引随 file ID 与实例 UUID 提交编码字节 BLAKE3-256 摘要；读出的同一份有界字节摘要不符按未命中且保原文件。服务端转发不解码，客户端接纳与管理端探测、上传做完整媒体校验；发布前逐字节核 staging 副本。

**结果与保证**

`accept` 落盘败仍交内存图；管理 `commit` 仅持久替换成算完成，备好 staging 后进 `ServerModelSession.Effect` 门禁复核原成员资格并原子替换提交索引。

**所有权与时序**

成员移除重加、换表示、取消或封口立撤资格。**锁序不变量**：`commit` 退出 effect gate 后、返回调用方前，再获运行时锁通知 `ServerResourceRuntime` 撤区域保留（仅内存交付不通知），运行时不在持锁期回调 storage 或 session（[图片失效](../server-resources/overview.md#图片失效与旧请求)）。reload 使旧独立图版本失效。

### 数据库执行

**边界与权威**

Java 管区域、业务键、资格与原子发布；native 私有持 SQL、schema、连接与短事务，不露 SQL、游标或原始错误码。

| 业务角色 | 文件路径 | Epoch | Rev | 日志模式 |
|---|---|---|---|---|
| `PlayerData` | `<DATA/data\|gameDir/ysm>/preferences-c4.sqlite` | 4 | 3 | WAL |
| `Catalog` / `Remote` | `f/{catalog,remote}-c1/index.sqlite` | 1 | 1 | WAL |
| `Bake` | `f/bake-c1/index.sqlite` | 1 | 1 | DELETE（只读不改目录） |

**前置条件与输入**

- **目录与编号**：native `DatabaseFile` 按角色与独立 epoch 生目录名（换代留旧不迁移，升 rev 沿原目录）；每库 `allocator` 供单调 `uint64` 序列（16 位小写十六进制文件名，跨有符号边界分批领、跳过已占用，允许空洞，发布前禁覆同名成品）。
- **来源索引**：仅存源摘要与分行诊断，新转换对象、来源与诊断同事务提交（发布败仍可用模型但不授权启动清理）。
- **Java ↔ native SQLite 协议**：native 拒内部符号链接与非普通文件，`PRAGMA application_id` 验角色、`storage_meta.compatibility_epoch` 验 epoch、`PRAGMA user_version` 验 revision；仅新建空文件许建表初始化，低 rev 拒，同 epoch 高 rev 开已知能力留未知扩展，败不动原文件；索引位置列 SQLite `INTEGER`，Java/JNI `long` 按无符号 `uint64` 位模式传递；统一 `synchronous=NORMAL`。

**结果与保证**

批量请求按连接绑定上限分片且由业务请求定事务边界，按位置查询保序、重复键与缺失位；批量写核实际变更行数（多来源共用转换产物须全解关联才删文件）。`StorageResult` 分 `FOUND`/`MISSING`/`COMMITTED`/`REJECTED`/`FAILED`/`CANCELLED`（枚举由 `storage.proto` 定，故障不伪装 `MISSING`；`SUPERSEDED` 仅 Java 归并用）。每 JNI 句柄复用请求/回复区，同步窗口 Quickbuf 编码并把借用 `StorageReply` 解码为独立值（请求编码败未执行；回复编解码败取回已录事务态；交付错抛 `StorageDeliveryException` 沿用已得提交/回滚/未知态，禁自动重放）。**观察回调 JNI 寿命**：仅当前 JNI 调用期有效，不占 SQLite busy 预算。

**所有权与时序**

`DatabaseWork` 单 worker 串行有界作业持 `NativeCancellation`，缓存作业根登记借用于发布前还，同步取消等作业返。`NativeCoordination` 升 `EXCLUSIVE` 放 admission 锁前必先恢复 `SHARED`（不受取消阻断）。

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
