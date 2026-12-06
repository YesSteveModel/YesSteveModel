# 网络

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

网络层依托同一 Minecraft `Connection` 传递目录、资产、模型选择与表现状态，负责物理帧校验、路由、类型化组装与发送终态；目录/授权/选择归模型会话层，Native 层仅做压缩与哈希。依据：[有界分发](../../product-decisions/requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)、[模型授权](../../product-decisions/decisions/model-authorization.md)、[信任边界](../../product-decisions/decisions/trust-boundaries.md)、[Protocol V1](../../standards/protocol-v1/README.md)。下级：[玩家状态](player-state.md#seam-contract)。

## Seam Contract

- 字节流结构与类型化交付：[帧准入与类型化交付](#帧准入与类型化交付)。
- 连接业务资格与退出撤销：[连接业务资格与撤销](#连接业务资格与撤销)。
- 数据源移交与发送终态：[传输接管与发送终态](#传输接管与发送终态)。

### 共同规则

适用范围：本页三项契约。

```mermaid
flowchart LR
    Authority["模型会话：已提交事实"] -->|目录通知| Dispatch["全局 dispatch"]
    Demand["客户端需求 owner"] -->|类型化请求| Admission["结构验证 + 领域准入"]
    Admission -->|已接纳的数据源| Dispatch
    Dispatch -->|有界帧| Transport["对应 Minecraft Connection"]
    Transport -->|已验证帧| Receiver["类型化接收器"]
    Receiver -->|完整候选集| Session["会话目录与激活"]
    Receiver -->|已验证内容| Storage["存储提交"]
    Receiver -->|完整展示结果| Page["页面 owner"]
    State["选择与表现状态"] <-->|独立消息| Authority
```

#### 失败归属

非法输入入口拒收；权限拒绝、`BUSY`、`UNAVAILABLE` 与取消仅结束该次请求，不升级断连。内部交付违约保留原原因与责任身份，按[普通失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)收尾。强制选择走普通 grant，`RESTRICTED_AUTH` 照常生效。缺口见[网络问题](../../status/known-issues/network.md)。

### 帧准入与类型化交付

**边界与权威**

传输层仅管帧格式、方向、长度、压缩与字节恰好消费完（短消息 simple frame，大消息/附件 full frame）；业务键、授权、完成判定与发布归各类型负责方。固定消息集限定远端能力，descriptor 禁指宿主路径/URL/类/后端，磁盘读写由[存储](../model-management/storage/overview.md)限定；兼容边界见[协议兼容决策](../../product-decisions/decisions/session-failure.md#ddprotocol-compatibility-has-bounded-cost)。

**前置条件与输入**

#### 接收准入与执行权限

服务端先验结构、推高水位序号，再核 `ServerModelSession` 目标身份、成员、用途与权限（受保护块权限早于数据源查找，完整 descriptor 通过后才建数据源计划），落实[客户端输入校验](../../product-decisions/decisions/trust-boundaries.md#ddvalidate-client-before-effect)；客户端信任普通业务并守[能力底线](../../product-decisions/decisions/trust-boundaries.md#ddtrusted-server-with-capability-floor)。展示来源：pack 封面按完整地址匹配公开根（合法 symlink 仍须复核且目标为普通文件）；普通展示图限 icon 或已验证 Manifest 声明头像/前景/背景；预览图内嵌走 `acquireChunk`、独立走 `acquirePreview`，真实读错按失败不伪装 `ABSENT`。

**结果与保证**

目录先于资产送达；本地 cache 命中不附权限，提交与激活仍依[模型会话](../model-management/sessions/overview.md)资格。接收器拒 descriptor 覆盖外自然键，完整校验后发布；单帧关闭不撤已移交 backing，投递/接纳失败由仍持 payload 方归还。预览回包按原描述符校验：内嵌图（原块或等价静态编码）过尺寸与像素上限后仅供展示（零缓存写入）；独立图有效回包按 `ContainerId` 尝试写独立缓存。原会话写窗口核成员与 `PreviewRevision`，仅采纳独立图 `ABSENT` 或确定性媒体拒绝作缺图观察；内嵌失败及其他错误交页面并保留重浏览资格。

**失败与拒收**

非法帧、超限载荷或未知类型入口拒收；组装越界、覆盖不全或内容/像素越限即终止并释中间数据，不发半成品。

### 连接业务资格与撤销

**前置条件与输入**

Netty 线程无领域写权限：适配器捕精确 `Connection` 与跨线程 backing 交主线程，执行入口复核原连接与原负责方，不借新会话执行旧请求。授权有效期见[请求时授权](../../product-decisions/decisions/model-authorization.md#ddrequest-time-authorization)。

**结果与保证**

业务资格独立于目录 `ACTIVE`：`ClientModelSession` 仅向精确连接发 `ACCEPT` 成功后发布协商策略（同 Hello 复用），选择/状态/控制消息无需等目录发布。显式 Local 对同 Hello 至多回一次 `DECLINE`；服务端仅 `PENDING -> DECLINED` 接纳，迟到/重复不改终态。DECLINE 仅开放非玩家追踪与[运行许可](../../standards/protocol-v1/README.md#decline-运行许可)。

**所有权与时序**

一连接至多一会话，publication 与传输 ID 流随连接替换重置。客户端 `current/state` 查询消费[共享事实读写窗口](../integration/overview.md#共享事实读写窗口)，写入口与跨帧同步 getter 归连接负责方独占；绘制按需交接单实体不触发 failure/disconnect/replacement。

#### 连接撤销交接

替换与断连共用清理入口：先摘活跃连接使旧资格失效，再分头终结旧传输、组装、激活及远端视图；迟到结果仅归还自身持有，不写新权威。

```mermaid
flowchart TB
    Revoke["摘除旧 current connection"] -->|撤销资格| Business["握手业务与领域提交"]
    Revoke -->|终结本连接| Transfer["传输与组装"]
    Revoke -->|退休本域| Projection["激活与玩家、实体、世界视图"]
    Late["旧连接迟到结果"] -->|仅归还自身持有| Close["原 owner 清理"]
    Shared["进程 Catalog、worker、合法 Ready 与缓存"] -. 独立寿命 .-> Keep["按各自 owner 继续保留"]
```

断连不等也不清进程 Catalog、worker、已注册图像、已验证磁盘 cache 或本地配置/持久化选择；Netty 排空不代表原连接已核对或共享资源结束。停服结束本服务会话与 dispatch，进程资源见[运行作用域](../runtime/overview.md)。

**失败与拒收**

目录组装/提交/激活失败关激活、补图批次与资产传输并退回 intrinsic default，保留已协商资格；版本不匹配、非法帧、冲突 Hello、发布永久失败或断连/替换同时撤资格并清玩家状态。DECLINE 失败仅结束服务器实体用途。

**证据与依赖**

依赖[模型会话](../model-management/sessions/overview.md#seam-contract)。

### 传输接管与发送终态

**边界与权威**

服务端实例唯一持 `ResourceDispatchWorker`，接纳后独占读取游标、背压、重试与关闭权。

**前置条件与输入**

业务负责方在申请前建立；transfer tick 轮询未就绪成员，已 Ready 推游标不回退，等待期不重申。`RangePacket` 构造建独立 Ready 保留，整批构完统一释申请临时使用权，中途失败即关已构 packet 并释使用权。四层保护（全局限速、传输背压、单玩家配额轮转/FIFO、客户端防抖）保障[gameplay 优先](../../product-decisions/decisions/workload-budget.md#ddgameplay-traffic-precedes-asset-distribution)。

**结果与保证**

同请求完整子 packet 集合在单临界区全有或全无移交 dispatch：拒收/抛错调用方回滚并关闭；入队后关闭权归 dispatch，会话退出仅撤资格并取消 packet。仅 `trySend` 成功推游标，监视器锁内只摘已结束条目，物理关闭与回调在锁外执行，防反向锁顺序。

#### 事实提交与通知

服务端仅在逻辑包全分片入队后推发送基线；目录/许可/本人处置/追踪快照共用 FIFO 保留名额防饿死。`ModelSessionDelivery` 从最后完整入队视图推向当前权威：合并 delta 与 full 均超限且相邻变化可逐次交付时按实际入队基线分批发 delta（冲突环先移后补，撤权先发原址拒绝），每批完整入队才消耗 transfer ID；目录全入队后放行本人处置与追踪快照。客户端写窗口整批校验四类集合，留身份/公开地址/访问分类未变激活态，合法 delta 与基线冲突留原视图。[权威提交与通知](../model-management/sessions/overview.md#权威提交与通知) · [玩家状态](player-state.md)

**所有权与时序**

资源文件按游标读，瞬态失败原地重建帧；完整发布入队固定分片、结束一次释放。后续快照依赖的发布永久失败时，dispatch 封口并交主线程结束模型发布。

#### 超帧动作与子传输

全命中本地 cache 不分配 ID；单帧可装建一次传输；超限按序启有限子传输，各自独立准入/组装/取消/结束，父传输不持子 backing。任一失败/取消停未启并取消进行中子项，已写不可变 cache 不回滚；全就绪后父传输一次性发布。

#### 显式管理补图

连接作用域装配 `PreviewRepairBatch`，经 `PreviewRepairTransport` 查缺图并对照成员与预览版本，逐项拉块生成并由 Forge 适配器在客户端 tick 按背压分片上传（生成 worker 不阻塞网络）。服务端每次准入复核 level 2 权限与精确已发布身份，`RenderTargetChunkPlan` 仅校验主目标默认依赖，`PreviewStore` 持久提交回 `COMMITTED` 才计成功。`ServerPreviewWork` 配额覆组装、迟到 worker、读取与已入队 source；管理块读取保留在拒收/未启退出时由资源侧归还，已交 dispatch 者仅由 packet 物理关闭回调归还（不依赖 session tick，取消不提前释放）；目录/协议失败或断连关批次，迟到结果由原请求/批次清理。

**失败与拒收**

已接纳 source 读取/生产失败时，dispatch 关闭 source 并交回业务负责方，不转 `ABSENT` 或伪装成功。

**证据与依赖**

依赖[存储](../model-management/storage/overview.md#seam-contract)与[服务端资源](../model-management/server-resources/overview.md#seam-contract)。

## 设计取舍

- **按游标重读**：局部 I/O 换有界内存驻留与单一关闭权。
- **单临界区移交与锁外回调**：拒绝快照猜容量，消除反向锁顺序。

## 实现与验证入口

| 关注点 | 代码入口 |
|---|---|
| 帧与路由 | `NetworkHandler`、`FrameCodec`、`ProtocolInbound`、`NetworkPayload` |
| 连接与资格 | `ClientModelService`、`ClientSessionScope`、`ClientConnectionProtocol`、`ClientModelSession` |
| 目录基线 | `ModelSessionDelivery`、`ServerModelSession` |
| 资产与预览 | `ClientAssetTransfer`、`ServerAssetTransfers`、`ClientAssetRepository`、`ClientPreviewGenerator` |
| 管理补图 | `PreviewRepairBatch`、`PreviewRepairTransport`、`ServerPreviewWork`、`RenderTargetChunkPlan` |
| dispatch | `ResourceDispatchWorker`、`RangePacket` |
| 状态与验证 | [玩家状态](player-state.md)、[网络问题](../../status/known-issues/network.md) |
