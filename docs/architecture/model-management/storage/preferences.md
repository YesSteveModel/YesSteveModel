# 玩家偏好与周期提交

上级契约：[模型存储](overview.md#seam-contract)。

## 职责与边界

`PlayerPreferences` 供客户端偏好读写与 Roaming 跨版本首次继承，经 `StorageWriteBuffer` 排入逻辑序并借[数据库执行域](overview.md#数据库执行)异步落盘（远端 usage 走[独立缓冲](overview.md#remote-使用事件)）。不负权限、模型可用性或同步。

| 类型 | 键 | 说明 |
|---|---|---|
| Roaming | `UUID + 发布身份` | 明确空值为已存在记录；intrinsic 与普通默认隔离 |
| 收藏 | `UUID + 完整 ModelId` | keyset 分页含已取消成员，空页结束 |
| 纹理偏好 | `UUID + 完整 ModelId` | ≤ 256 B 严格 UTF-8，独立于 clear 与继承 |
| Local selection | `UUID` | 发布身份、纹理与可选完整地址（intrinsic 省纹理/地址） |

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 读取、更新与首次继承 UUID 偏好 | [偏好读写与首次继承](#偏好读写与首次继承) |
| 合并高频更新、观察提交与关闭缓冲 | [周期提交与关闭](#周期提交与关闭) |

### 偏好读写与首次继承

**边界与权威**

Java 验业务值、布局与 donor；native 保证同作用域字段更新与首次填充各自原子提交。偏好为主数据，不可从缓存重建。

**前置条件与输入**

固定[偏好目录](overview.md#数据库执行)懒建 `PlayerData`，各表以网络序 16 B UUID 隔离账号：
- `roaming_scope` / `roaming_value`：以 `UUID + 完整发布身份` 定位（移动与换容器不影响），清空仅删字段留作用域阻止再继承；字段按 `(scope_id, name)` 存 1–32 B 严格 UTF-8 与有限 `F32` 原始无符号位（保 `-0.0`，JNI 传名数组与等长 `fixed32` 位模式），无整条或字段数量上限；恢复仅采当前布局字段并保留库内未声明字段。
- `local_selection`：原子更新发布身份、纹理与完整地址（缺省用 SQL `NULL`，空串视损坏；地址单独限 1 MiB 严格 UTF-8）；`favourite` 取消存 `0` 保分页游标，与 `texture_preference` 独立更新。

**结果与保证**

仅带版本命名模型在目标作用域 `Missing` 时触发 Roaming 继承：按 `UUID + family@` 分页查严格更低版本（SemVer 优先再 ASCII 序取最大 donor），无更低版本才精确查无版本 `family`，仍缺写明确空值。无版本仅作来源，`hash:` 与 intrinsic 不参与；明确空值为有效 donor，选中 donor 损坏则恢复失败，均不续退。仅复制目标布局声明的同名字段（交集为空仍写明确空值）；native 短事务内插缺项，遇并发已写返已有值，不改 donor 或收藏。

**所有权与时序**

多线程投同 FIFO：`QUEUED` 拿配额，主线程 `tick` 定序变 `ACCEPTED` 并更新内存覆盖层（读先查覆盖层，旧完成仅撤自身覆盖；分页不保跨页一致）。纯读弱持 `StorageQuery` 执行前提强引用；写、clear 与恢复强持 `Operation`；启动预热无玩家时复用 `readSelection`。

**失败与拒收**

整值替换前验原记录，损坏保原数据；clear 可清损坏或不兼容键。查败临时降级：Roaming 报一次 ERROR，用临时空值继续并暂停该 scope 持久化（换模或 clear 恢复，[脚本同步](../../../product-decisions/decisions/script-sync.md#bconly-local-player-roaming-persists)）；收藏任页败整份为空；Local selection 败临时用普通 `builtin:default` 不写盘。

**证据与依赖**

依赖[数据库执行](overview.md#数据库执行)与[固定区域](overview.md#固定区域与目录观察)；测试见 `PlayerPreferencesTest`、`SharedStorageProcessTest`。

### 周期提交与关闭

**边界与权威**

主线程定逻辑序并维护内存覆盖，其他线程仅投递。

**前置条件与输入**

`ClientModelService.tick` 按单调时钟推进批次。

**结果与保证**

无活动批时按时间窗或阈值触发有界批量提交；读、`clear`、恢复与纹理写入促其序号及之前操作提前提交；在途与覆盖层均有界（满返 `FULL`；覆盖层满先汰最老已结束失败键）。同归并窗口内 Roaming 增量按 `(scope, name)` 留末值、其他偏好按完整键留末值，旧项返 `SUPERSEDED`；读（含命中覆盖层）、`clear` 与恢复截断归并；同作用域完整替换后的增量分段执行。

Worker 将同段跨玩家、跨表普通写入合为单次 JNI 写请求与单事务（任一项败整段回滚，同批他段独立）；选择或纹理写入先批量预读校验，native 获写锁后复核 SQLite 表示，期间允许他进程提交。

**所有权与时序**

会话快照读后编辑不改已发布数组；仅增量覆盖时读在数据库域补齐其余字段并按 FIFO 叠加。确定 `COMMITTED` 撤自身覆盖，`NOT_COMMITTED`/`UNKNOWN` 保留，每操作至多试一次。受控关闭先停生产者再 `closeAndDrain()`：封口结未接纳项，同步排空已接纳后 owner 关 `DatabaseWork` 与 native；[JVM 退出](../../runtime/overview.md#jvm-进程退出)丢未落盘态。

**失败与拒收**

入口返 `QUEUED`/`FULL`/`CLOSED`；落盘败保留主线程已采用选择与表现。

**证据与依赖**

依赖[偏好读写](#偏好读写与首次继承)与[数据库执行](overview.md#数据库执行)；测试见 `StorageWriteBufferTest`。

## 设计取舍

Java 分页选 donor、native 短事务首次填充免跨语言 SemVer 与长占写锁；Roaming 增量多行 UPSERT 仅写脏字段（空作用域阻再继承），完整替换与首次填充严格插入。合并提交降 JNI 与事务次数，代价是同段共享失败且 JVM 退出可能丢未落盘态。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `PlayerPreferences` / `StorageWriteBuffer` | 无宿主偏好门面与 donor 编排；FIFO 定序、覆盖层、归并与 `closeAndDrain` |
| `DatabaseWork` / `NativePlayerData` | 按 FIFO 在数据库执行域分段提交，返回各段提交状态 |

验证与构建见[验证政策](../../../verification/policy.md)与[构建指南](../../../build.md#java-代码格式)。
