# 玩家偏好与周期提交

上级契约：[模型存储](overview.md#seam-contract)。

## 职责与边界

`PlayerPreferences` 供客户端偏好读写与 Roaming 跨版本首次继承，经 `StorageWriteBuffer` 排入逻辑序列并借[数据库执行域](overview.md#数据库执行)异步落盘（远端 usage 走[独立缓冲](overview.md#remote-使用事件)）。不负权限、模型可用性或同步。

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

Java 验业务值、布局与 donor；native 保证同一作用域的字段更新与首次填充各自原子提交。偏好为主数据，不能从缓存重建。

**前置条件与输入**

固定[偏好目录](overview.md#数据库执行)懒建 `PlayerData`。`roaming_scope` 以 16 B 玩家 UUID 和完整发布身份唯一定位，模型移动与容器替换不影响匹配。清空只删除字段，保留作用域以阻止下次加载再次继承。

`roaming_value` 按 `(scope_id, name)` 存一行，名称为 1 至 32 B 的严格 UTF-8。有限 `F32` 的原始位按无符号整数保存，保留负零。JNI 通过 Protobuf 传递名称数组和等长的 `fixed32` 位模式数组。Roaming 无整条 1 MiB 预算或本地字段数量上限。恢复时仅采用当前布局内的字段，同一身份下未声明的字段保留在库中。

`local_selection` 的发布身份、纹理与完整地址在同一条记录中原子更新。地址缺失用 SQL `NULL` 表示，空串视为损坏。地址按严格 UTF-8 单独限制在 1 MiB，避免受索引键长度约束。`favourite` 与 `texture_preference` 独立更新，取消收藏保存为 0 以保留分页游标。各表均以网络字节序的 16 B 玩家 UUID 隔离账号。

**结果与保证**

结果分 `Missing`/完整值/已提交/失败/取消。只有带版本的命名模型在目标作用域为 `Missing` 时才触发 Roaming 继承。按玩家与 `family@` 前缀分页查询，从严格更低的版本中按 SemVer 再 ASCII 序取最大 donor。仅在没有更低版本时，按同一玩家与无版本的 `family` 精确查询；仍缺失则建明确空值。无版本模型只能作为来源，`hash:` 与 intrinsic 不参与继承。明确空值也是有效 donor，选中的 donor 损坏时恢复失败，两种情况都不会继续回退。仅复制目标布局仍声明的同名字段，交集为空也写入明确空值。native 在同一短事务内插入缺失记录，若并发写入已先完成则返回已有值。继承不修改 donor 或收藏。

**所有权与时序**

多线程投同一 FIFO：`QUEUED` 仅拿到配额，主线程 `tick` 定序后变 `ACCEPTED` 并更新内存覆盖层（读先查覆盖层，旧完成仅撤自身覆盖；分页不保跨页一致）。纯读 `StorageQuery` 弱持有，执行前提强引用；写/clear/恢复强持 `Operation`（`restoreRoaming` 启后仍可完成首次填充）。启动预热显式 `LOCAL` 无玩家时复用 `readSelection`。

**失败与拒收**

整值替换前校验原记录，损坏时保留原数据；clear 可清损坏/不兼容原键。查败临时降级：Roaming 报一次 ERROR，临时空值继续并暂停该 scope 持久化（换模/clear 恢复，[脚本同步](../../../product-decisions/decisions/script-sync.md#bconly-local-player-roaming-persists)）；收藏任页败整份为空；Local selection 败临时用普通 `builtin:default` 不写盘。

**证据与依赖**

依赖[数据库执行](overview.md#数据库执行)与[固定区域](overview.md#固定区域与目录观察)；测试见 `PlayerPreferencesTest`、`SharedStorageProcessTest`。

### 周期提交与关闭

**边界与权威**

主线程定逻辑序并维护内存覆盖，其他线程仅投递。

**前置条件与输入**

`ClientModelService.tick` 按单调时钟推进批次。

**结果与保证**

无活动批时，首项满 1 s 或待执行满 64 项触发提交，每批最多 64 项。读、`clear`、恢复和纹理写入会促使其序号及之前的操作提前提交。总在途上限 256，满返 `FULL`，操作结束归还额度。覆盖层最多 256 键，满时先淘汰最老的已结束失败键。

同一归并窗口内，Roaming 增量按作用域与字段名留末值，其他偏好按完整键留末值，被归并的旧项返回 `SUPERSEDED`。读（含命中内存覆盖的读）、`clear` 和恢复截断归并。若同一作用域的完整替换后又有增量，增量依赖替换结果，两者分段执行。

数据库 worker 将同一段内不同玩家、不同表的普通写入合为一次 JNI 写请求，所有 SQL 分片共享一个事务。段内任一项失败会使整段回滚，同批其他段仍可独立完成。选择或纹理写入另有一次批量预读，供 Java 校验已有值。native 取得写锁后再检查 SQLite 表示，两次检查之间允许其他进程提交。

**所有权与时序**

会话持有完整命名状态，读取快照后再编辑不会修改先前发布的数组。只有增量覆盖时，读操作在数据库执行域内取得其余字段，按 FIFO 叠加已接纳的变更。确定 `COMMITTED` 撤自身覆盖；`NOT_COMMITTED`/`UNKNOWN` 保留；每操作至多试一次。受控关闭先停生产者再 `closeAndDrain()`：封口结未接纳项，同步排空已接纳后 owner 关 `DatabaseWork` 与 native。[JVM 退出](../../runtime/overview.md#jvm-进程退出)丢未落盘态。

**失败与拒收**

入口返 `QUEUED`/`FULL`/`CLOSED`；落盘败留主线程已采用选择与表现。

**证据与依赖**

依赖[偏好读写](#偏好读写与首次继承)与[数据库执行](overview.md#数据库执行)；测试见 `StorageWriteBufferTest`。

## 设计取舍

Java 分页选 donor，native 短事务首次填充，避免跨语言实现 SemVer 和长期占用写锁。Roaming 增量用多行 UPSERT 写脏字段，切模时不补零。这样首次稀疏写入的成本随脏字段数增长，空作用域仍可阻止再次继承。完整替换和首次填充使用严格插入，重复字段会使事务失败。SQL 分片大小不限制本地字段总量。

合并提交减少跨语言调用和事务次数，代价是同段操作共享失败结果。JVM 退出可能丢失尚未提交的状态。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `PlayerPreferences` / `StorageWriteBuffer` | 无宿主偏好门面与 donor 编排；FIFO 定序、覆盖层、归并与 `closeAndDrain` |
| `DatabaseWork` / `NativePlayerData` | 按 FIFO 在数据库执行域分段提交，返回各段的提交状态 |

验证与构建见[验证政策](../../../verification/policy.md)与[构建指南](../../../build.md#java-代码格式)。
