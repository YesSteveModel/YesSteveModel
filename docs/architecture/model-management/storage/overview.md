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

内联容器核 preamble digest、chunk table 与精确总长（同 CID/profile 复用 metadata 证明，重开仍核完整布局），普通 payload 消费时验；远端分验 preamble、连续 metadata prefix 与外置 chunk（[容器规范](../../../standards/asset-container.md#模型目录准入-profile)）。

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

#### Remote 使用事件

接收者采用远端目标/展示图/音频后按区域、`ContainerId` 与 UTC 秒打点。`RemoteUsageBuffer` 独立于偏好缓冲，按键合并最大值，满可丢弃；同时至多一批在 `DatabaseWork` 执行（借根登记），SQLite 原子留最大值。

#### 共享存储与清理

- **扁平池与 ID/Token**：`CACHE/f` 下 `converted`/`bake`/`remote`/`preview` 对应 `c`/`b`/`r`/`p`（`s/` staging），`f/admission.sqlite` 与 `f/consumers.sqlite` 保护（旧布局不动）。ID 分配器单调 `uint64`（16 位小写十六进制文件名），`file ID` 与实例 `UUID`、来源事实与对象归属分离，迟到损坏仅撤原 token。
- **`CacheRootCoordinator` 锁序**：普通步骤共用实际根公平读锁，覆盖查索引/建 staging 至登记 `(pool, fileId, token)`（至 JVM 结束）；缓存 channel 接借用后开返即放读锁，延迟重开重经门禁；发布依次进根读锁 → 提交门禁 → DB 作业。写锁覆盖 native 独占、维护与共享保护恢复，恢复败先封根再放写锁。多根不同时持 admission 锁。
- **清理与预约**：每根首扫收尾至多试一次（全源完成提交，无日期或满 72 h 到期，UTC 回拨不提前；reload 不触发）。独占窗口必要库均 existing-only 打开，任缺/批次错整轮放弃；按“撤原 token → 受检删文件 → 清归属”回收 `converted`/`bake`，中途错不回滚也不推日期。`prune-next [all]` 同事务清日期并推 revision，全局根仅接纳 `all` 后追加回收其他 schema。

**失败与拒收**

显式关闭序：封新工作 → 依次结 Catalog、运行时、派生工作、写缓冲、数据库与同步借用 → 退根登记（JVM 退出靠原子发布与短事务保合法）。

### 独立图片与提交资格

**边界与权威**

经 `ContainerId` 弱关联。声明内嵌图走容器/精确块/回包，败即报错；未声明才探独立缓存，坏独立图按未命中（[普通预览回包](../../../standards/protocol-v1/README.md#普通预览回包)）。

**前置条件与输入**

服务端从 `PreviewStore` 读有界字节（缺/长 0 返 `ABSENT`）；客户端接纳与管理端探测/上传做完整媒体校验，`accept`/`commit` 复用校验并在 staging 逐字节核副本。

**结果与保证**

`accept` 落盘败仍交内存图；管理 `commit` 仅持久替换成算完成。备好 staging 后进 `ServerModelSession.Effect` 门禁复核原成员资格并执行 atomic move 与索引提交。

**所有权与时序**

成员移除重加、换表示、取消或封口立撤资格。**锁序不变量**：`commit` 退出 effect gate 后、返回调用方前，再获运行时锁通知 `ServerResourceRuntime` 撤区域保留（仅内存交付不通知），运行时不在持锁期回调 storage/session（[图片失效](../server-resources/overview.md#图片失效与旧请求)）。reload 使旧独立图版本失效。

### 数据库执行

**边界与权威**

Java 管区域、业务键、资格与原子发布；native 私有持 SQL、schema、连接与短事务，不露 SQL/游标/原始错误码。

| 业务角色 | 文件路径 | Epoch | Rev | 日志模式 |
|---|---|---|---|---|
| `PlayerData` | `<DATA/data\|gameDir/ysm>/preferences-c2.sqlite` | 2 | 1 | WAL |
| `Catalog` / `Remote` / `FileIdAllocator` | `f/{catalog,remote,ids}.sqlite` | 1 | 1 | WAL |
| `Bake` | `f/bake.sqlite` | 1 | 1 | DELETE（只读不改目录） |

**前置条件与输入**

**Java ↔ native SQLite 协议**：native 拒内部符号链接/非普通文件，`PRAGMA application_id` 验角色、`storage_meta.compatibility_epoch` 验 epoch、`PRAGMA user_version` 验 revision。仅本次新建空文件许写事务建表初始化；低 rev 拒，同 epoch 高 rev 开已知能力留未知扩展，败则原文件不动。索引位置列 SQLite `INTEGER`，Java/JNI `long` 按无符号 `uint64` 位模式传递。统一 `synchronous=NORMAL`。

**结果与保证**

`StorageResult` 分 `FOUND`/`MISSING`/`COMMITTED`/`REJECTED`/`FAILED`/`CANCELLED`，故障不伪装 `MISSING`。复杂结果由 native owner 保护，Java 接管立复制并关 owner；交付错抛 `StorageDeliveryException` 沿用已取得提交/回滚/未知态，禁自动重放。**观察回调 JNI 寿命**：仅当前 JNI 调用期有效，不占 SQLite busy 预算。

**所有权与时序**

`DatabaseWork` 单后台 worker 串行有界作业（满拒、空退、连接留至 owner 关），持 `NativeCancellation`。缓存作业接根登记借用于发布前归还；同步取消等作业返防越界。`NativeCoordination` 升 `EXCLUSIVE` 放 admission 锁前必先恢复 `SHARED`（不受取消阻断）。

**失败与拒收**

无法恢复干净态或路径校验错即封库；工作域结返 `CLOSED`。

**证据与依赖**

测试见 `NativeStorageIntegrationTest`、`DatabaseWorkTest`、`SharedStorageProcessTest`、`storage_test.cc`；边界见[支持状态](../../../status/support-and-verification.md)。

## 设计取舍

Native 封装 SQLite 与协调锁防散落；文件名 `epoch` 隔离与原位初始化以冷索引换跨版本互不污染；Java 标准库路径复核换跨平台一致（前提单次访问期目录稳定）。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ProcessAssetPaths` / `CacheRootCoordinator` | 路径冻结、受检目录观察与实际根公平读锁 / 独占写锁 |
| `ChannelReadPhase` / `AtomicSharedCache` | 只读串行 I/O 与延迟关闭；staging 预留与 atomic move |
| `ModelStorageInfra` / `DatabaseWork` / `DerivedStorageWork` | 单 worker 数据库域与派生持久化域 |
| `NativeCache{Catalog,Remote}` / `NativeBakeIndex` / `NativeFileIdAllocator` / `NativePlayerData` | 五类业务库 JNI 门面与 `NativeCoordination` |
| `ConvertedSourceIndexStore` / `RemoteModelStore` / `PreviewStore` / `CachePruner` | 精确索引、远端接力、预览提交与独占清理 |
