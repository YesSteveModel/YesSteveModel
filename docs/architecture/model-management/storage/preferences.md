# 玩家偏好与周期提交

上级契约：[模型存储](overview.md#seam-contract)。

## 职责与边界

`PlayerPreferences` 供客户端偏好读写与 Roaming 跨版本首次继承，经 `StorageWriteBuffer` 排入逻辑序列并借[数据库执行域](overview.md#数据库执行)异步落盘（远端 usage 走[独立缓冲](overview.md#remote-使用事件)）。不负权限、模型可用性或同步。

| 类型 | 键 | 说明 |
|---|---|---|
| Roaming | `UUID + 发布身份` | 明确空值为已存在记录；intrinsic 与普通默认隔离 |
| 收藏 | 普通 `ModelId` | keyset 分页含已取消成员，空页结束 |
| 纹理偏好 | `UUID + 完整 ModelId` | ≤ 256 B 严格 UTF-8，独立于 clear 与继承 |
| Local selection | `UUID` | 发布身份、纹理与可选完整地址（intrinsic 省纹理/地址） |

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 读取、更新与首次继承 UUID 偏好 | [偏好读写与首次继承](#偏好读写与首次继承) |
| 合并高频更新、观察提交与关闭缓冲 | [周期提交与关闭](#周期提交与关闭) |

### 偏好读写与首次继承

**边界与权威**

Java 验业务值、布局与 donor；native 按完整键查、整值写事务与原子首次填充。偏好为主数据，不能从缓存重建。

**前置条件与输入**

固定[偏好目录](overview.md#数据库执行)懒建 `PlayerData`。Roaming 为命名数组格式 1（≤ 128 唯一字段，名非空 ≤ 32 B，有限 `F32`），读与继承核目标布局（未知字段直接败并留原记录）。Local selection v1 为版本字节 + 大端 u16 身份/纹理 + 可选大端 int32 完整地址（严格 UTF-8，≤ 1 MiB）。

**结果与保证**

结果分 `Missing`/完整值/已提交/失败/取消。Roaming 首次继承仅目标 `Missing` 触发：仅版本化命名模型参与（同 UUID/family、版本严格更低中按 SemVer 再 ASCII 序取最大 donor；明确空可作 donor，未版本化/`hash:`/intrinsic 不参与，无 donor 建明确空）；仅验最高版本 donor，非法/不兼容直接败不降级试更老版本；native 单短事务“缺则插，并发已写返已有”，不改 donor/收藏。

**所有权与时序**

多线程投同一 FIFO：`QUEUED` 仅拿到配额，主线程 `tick` 定序后变 `ACCEPTED` 并更新内存覆盖层（读先查覆盖层，旧完成仅撤自身覆盖；分页不保跨页一致）。纯读 `StorageQuery` 弱持有，执行前提强引用；写/clear/恢复强持 `Operation`（`restoreRoaming` 启后仍可完成首次填充）。启动预热显式 `LOCAL` 无玩家时复用 `readSelection`。

**失败与拒收**

普通写前验原记录，损坏留盘与覆盖；clear 可清损坏/不兼容原键。查败临时降级：Roaming 报一次 ERROR，临时空值继续并暂停该 scope 持久化（换模/clear 恢复，[脚本同步](../../../product-decisions/decisions/script-sync.md#bconly-local-player-roaming-persists)）；收藏任页败整份为空；Local selection 败临时用普通 `builtin:default` 不写盘。

**证据与依赖**

依赖[数据库执行](overview.md#数据库执行)与[固定区域](overview.md#固定区域与目录观察)；测试见 `PlayerPreferencesTest`、`SharedStorageProcessTest`。

### 周期提交与关闭

**边界与权威**

主线程定逻辑序并维护内存覆盖，其他线程仅投递。

**前置条件与输入**

`ClientModelService.tick` 按单调时钟推进批次。

**结果与保证**

无活动批时首项满 1 s 或待执行满 64 项提交（每批 ≤ 64）；读/clear/恢复促其序号及之前提前提交并截断归并窗口；同窗口同键留末值，旧项 `SUPERSEDED`。总在途上限 256（满返 `FULL`），单次 DB 结归还；覆盖层最多 256 键，满先淘最老已结失败键。worker 逐项独立事务，许部分成功。

**所有权与时序**

确定 `COMMITTED` 撤自身覆盖；`NOT_COMMITTED`/`UNKNOWN` 保留；每操作至多试一次。受控关闭先停生产者再 `closeAndDrain()`：封口结未接纳项，同步排空已接纳后 owner 关 `DatabaseWork` 与 native。[JVM 退出](../../runtime/overview.md#jvm-进程退出)丢未落盘态。

**失败与拒收**

入口返 `QUEUED`/`FULL`/`CLOSED`；落盘败留主线程已采用选择与表现。

**证据与依赖**

依赖[偏好读写](#偏好读写与首次继承)与[数据库执行](overview.md#数据库执行)；测试见 `StorageWriteBufferTest`。

## 设计取舍

Java 分页选 donor + native 短事务首次填充免跨语言 SemVer 与长占写事务；接受 JVM 退出丢近期态免 WAL 队列；共享缓冲 + 单键事务控总量降耦合，代价无批次原子提交点。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `PlayerPreferences` / `StorageWriteBuffer` | 无宿主偏好门面与 donor 编排；FIFO 定序、覆盖层、归并与 `closeAndDrain` |
| `DatabaseWork` / `NativePlayerData` | 统一数据库域执行单键短事务 |

验证与构建见[验证政策](../../../verification/policy.md)与[构建指南](../../../build.md#java-代码格式)。
