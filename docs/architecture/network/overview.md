# 网络

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

网络层依托同一 Minecraft `Connection` 传递目录、资产、选择与表现状态，负责帧校验、路由、类型化组装与发送终态；目录/授权/选择归模型会话层，Native 仅做压缩与哈希。依据：[Protocol V1](../../standards/protocol-v1/README.md)。下级：[玩家状态](player-state.md#seam-contract)。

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

非法输入入口拒收；权限拒绝、`BUSY`、`UNAVAILABLE` 与取消仅结束本次请求，不升级断连；内部违约按[普通失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)收尾。强制选择仍受普通 grant 与 `RESTRICTED_AUTH` 约束。

### 帧准入与类型化交付

**边界与权威**

传输层仅管帧格式、方向、长度、压缩与完整消费；业务键、授权、完成判定与发布归各负责方。固定消息集限定远端能力，descriptor 禁指宿主路径/URL/类/后端，磁盘 I/O 受[存储](../model-management/storage/overview.md)约束。

**前置条件与输入**

#### 接收准入与执行权限

服务端先验结构推序号，再核 `ServerModelSession` 身份/成员/用途/权限（受保护块授权早于数据源查找，完整 descriptor 通过才建计划）；客户端守能力底线。展示图须匹配公开根（symlink 复核普通文件）或已验证 Manifest，真读错不伪装 `ABSENT`。

**结果与保证**

块解码预算按容器逻辑字节计费；目录先于资产送达；本地 cache 命中不附权限，提交激活仍依[会话](../model-management/sessions/overview.md)资格。接收器拒 descriptor 外自然键，单帧关闭不撤已移交 backing，交付失败由持 payload 方归还。预览回包按描述符核验：内嵌仅展示不写缓存，独立按 `ContainerId` 写缓存；写窗口核成员与 `PreviewRevision`，仅独立图 `ABSENT`/确定性拒绝记缺图观察。

**失败与拒收**

非法帧、越界组装或内容/像素越限即终止并释中间数据，不发半成品。

### 连接业务资格与撤销

**前置条件与输入**

Netty 无领域写权限：捕精确 `Connection` 与 backing 交主线程，入口复核原连接与负责方，不借新会话执行旧请求。

**结果与保证**

业务资格独立于目录 `ACTIVE`：`ACCEPT` 发送成功即发布协商策略，选择/状态/控制不等目录。显式 Local 对同 Hello 至多回一次 `DECLINE`，服务端仅 `PENDING -> DECLINED` 不可逆接纳，仅开非玩家追踪与运行许可。

**所有权与时序**

单连接至多一会话，publication 与传输 ID 随替换重置；客户端状态走[共享事实窗口](../integration/overview.md#共享事实读写窗口)，单实体绘制不触发断连/替换。

#### 连接撤销交接

替换与断连共用撤销入口：先摘活跃连接撤旧资格，再终结旧传输、组装、激活与远端视图；迟到结果仅自清，不触新权威。

```mermaid
flowchart TB
    Revoke["摘除旧 current connection"] -->|撤销资格| Business["握手业务与领域提交"]
    Revoke -->|终结本连接| Transfer["传输与组装"]
    Revoke -->|退休本域| Projection["激活与玩家、实体、世界视图"]
    Late["旧连接迟到结果"] -->|仅归还自身持有| Close["原 owner 清理"]
    Shared["进程 Catalog、worker、合法 Ready 与缓存"] -. 独立寿命 .-> Keep["按各自 owner 继续保留"]
```

断连不清 Catalog、worker、已注册图像、已验证 cache 或本地持久化；Netty drain 不证明核对或共享资源结束。停服结束本服务会话与 dispatch（[运行作用域](../runtime/overview.md)）。

**失败与拒收**

目录失败关激活/补图/资产传输并退回 intrinsic default，保留协商资格；版本错、非法帧、冲突 Hello、永久发布失败或断连/替换撤资格并清玩家状态；`DECLINE` 失败仅结束服务端实体用途。

### 传输接管与发送终态

**边界与权威**

服务端唯一持 `ResourceDispatchWorker`，接纳后独占游标、背压、重试与关闭权。`RangePacket` 建独立 Ready 保留，整批构完释申请临时权（中途失败关已构 packet 并释权）；四层限流保障 gameplay 优先。

**结果与保证**

同请求子 packet 单临界区全有或全无移交 dispatch（拒收调用方回滚，入队后关闭权归 dispatch，会话退出仅撤资格并取消）。仅 `trySend` 成功推游标；锁内只摘终态条目，物理关闭与回调锁外执行防反向锁序。

#### 事实提交与通知

全分片入队才推基线；目录/许可/本人处置/追踪共用 FIFO 保底名额。`ModelSessionDelivery` 按最后完整入队基线推进（超限分批 delta，仅整批入队耗 transfer ID；目录全入队后放行本人处置与追踪）。客户端写窗口原子校验四集合，未变项保激活，冲突留原视图（[权威提交](../model-management/sessions/overview.md#权威提交与通知)）。

**所有权与时序**

文件按游标重读、完整发布固定分片；后续依赖发布永久失败时 dispatch 封口交主线程结束发布。

#### 超帧动作与子传输

全命中 cache 不占 ID；超限按序启有限子传输（独立准入/组装/取消，父不持子 backing）。任一失败停未启并取消进行中子项，不回滚不可变 cache；全就绪一次发布。

#### 显式管理补图

连接级 `PreviewRepairBatch` 按成员与 `PreviewRevision` 拉块生成并按背压上传；服务端复核 level 2、精确身份、主目标默认依赖与 `PreviewStore` `COMMITTED`。`ServerPreviewWork` 配额覆组装/迟到 worker/读取/入队 source；管理读保留拒收/未启由资源侧归还，入队 dispatch 仅由 packet 物理关闭回调归还（取消不提前释放）；目录/协议失败或断连关批次，迟到结果自清。

**失败与拒收**

已接纳 source 失败时 dispatch 关闭并交回负责方，不伪装 `ABSENT`。

## 设计取舍

- **按游标重读**：局部 I/O 换有界内存驻留与单一关闭权。
- **单临界区移交与锁外回调**：拒绝快照猜容量，消除反向锁序。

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
