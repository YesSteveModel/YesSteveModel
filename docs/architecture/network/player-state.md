# 玩家状态契约

上级契约：[网络](overview.md#seam-contract)。

## 职责与边界

同步完整模型选择、选择/实体增量与追踪快照。客户端持本地选择与生产者作用域；服务端独立准入并维护每玩家唯一当前选择。资源访问、安装与偏好持久化独立。

## Seam Contract

- 选择准备、本地提交与服务端准入：[选择请求与处置](#选择请求与处置)。
- 初值、变化增量与生产者资格：[表现报告与真实基线](#表现报告与真实基线)。
- 实体分流、追踪同步与瞬时事件：[权威更新与表现消费](#权威更新与表现消费)。
- 非玩家实体恢复、追踪与撤销：[载具与投射物指派](#载具与投射物指派)。

### 共同规则

适用范围：本页各项契约。

玩法与药水以服务端为准。`ModelInfoCapability` 独占已提交选择与恢复地址；`ServerModelSession` 持连接资格、目录、grant 与已见序号并只读借用。消息按当前 level entity ID 解析主体（服务端缺主体丢弃，客户端完整指派可待加入交付），接受 best-effort 漂移。

### 选择请求与处置

**前置条件与输入**

业务握手授接纳资格，客户端提交与服务端准入各自串行（细化[事实提交](overview.md#事实提交与通知)）。客户端以已发布目录/清单备字典与初值，本人接续仅推当前连接最新指派。

**结果与保证**

客户端同主线程写窗口原子提交本地并发一次完整 `SelectionChange`（失败留本地，由后续意图或权威推进）。服务端核连接/主体/本人实例后推已见正序号：主动选择核授权，接续匹配当前模型与纹理，成功存新生产者/字典/初值并留恢复地址；权威处置固定实例与序号。实体 tick 按“原 ID → 完整地址”核对既有选择；目录发布仅改 tick 输入，追踪与广播直读最近提交。

**所有权与时序**

管理指派与目录恢复先提交无生产者外观告观察者，再派本人接续（可晚于观察者）。登录/重生划定本人实例：服务端换人留外观/地址/mandatory 并终结旧生产者（跨维同）；客户端应用宿主包换代、取消旧准备并等新处置。连接序号单调递增，本人比较仅用本实例主动请求。握手先定目录与 grant 再核原记录（底本不足留原记录）；`PENDING`/`DECLINE` 跳过联机恢复，无通道仅核 mandatory。

**失败与拒收**

被拒、撤权或恢复无替代时，服务端提交无生产者 intrinsic default 并携序通知本人；客户端核实例与序号后退休旧生产者、切受管 intrinsic 并接续，旧实例请求与处置失效。

### 表现报告与真实基线

**边界与权威**

完整选择初值即状态起点，后续仅发变化增量，无窗口或周期 FULL。

**结果与保证**

完整下行自带字典入队前解码，增量在负责方窗口借当前字典解码。上报作用域由 `(UUID, 会话, 模型, 操作)` 限定，真实使用须匹配原操作/内容/资格（暂留 A 不借 B intent 或写 B 偏好；快捷键读当前安装，轮盘固定打开时实体与操作，停止与 `ysm.sync` 读窗口后复核）。服务端仅接纳匹配当前 intent 与会话的增量（切模关时改纹理整包丢弃），不存历史字典。`RoamingDictionary` 固定 `wireId -> localId` 交集；重复全量在远端布局超同步容量时仅覆已映射字段以保脚本写入，其余清零再写。

**所有权与时序**

reporter 在原安装 barrier 内消费观测并编码，发布数组只读；编码/发送/通知/偏好失败不回滚或重放。

### 权威更新与表现消费

**边界与权威**

`LocalPlayer` 忽略常规选择、`SelectionStateSync`（含 `sync`）与 `EntityTrack` 回显，消费强制默认、`SelectionDirective`、`EntityStateSync` 与独立 flags；`RemotePlayer` 消费完整状态与增量。

**结果与保证**

完整选择发观察者，增量/flags 发观察者与本人，带序处置仅发目标；开始追踪单播 `EntityTrack`；首次握手将自身全量、server flags 与待发处置并入初始目录同逻辑包并借宿主表补发远端 `EntityTrack`。增量须匹配当前 intent，`EntityTrack` 原子验证；`ysm.sync` 本地借用后先本地执行再尽力上行，远端安装前暂存并按 roaming/`sync` 原交错序消费（不提前推常规动画）。

**所有权与时序**

共用连接 FIFO，目录全入队后放行本人处置与追踪快照；登录/重生未完暂缓业务消息。`ClientPlayerStateOwner` 在当前 level 暂存待生成玩家选择与显示标志，加入交付，离场/卸载/断连清理。

#### 远端安装等待与消费

远端以 `(连接, intent, 模型, 字典)` 区分重复与新选择（轮盘重选值未变仍建新操作重建动画/物理；采用前播放增量可更新空初态，仅改 Roaming 不重取物理初值）。`ClientRoamingSession` 持最新网络状态，`PendingRemoteReplay` 有界暂存 full 基线、delta 段（单记写入字段集防覆写前序 `sync`）与 `sync` 副本；连接负责方计 `sync` 总容量，队列不持 packet/旧实例/lease。主线程选型先改目标并更新 Roaming/预算/队列再登记需求/intrinsic：同选重复 full 刷状态留待消费 `sync`，新操作或零接正 intent 还旧额度建新基线。队列消费绑安装并在脚本窗口串行推进（消费释容量，脚本副作用不回写最新网络状态，重装无待消费直用最新网络状态）。

**失败与拒收**

暂留旧模型无新资格；缺主体丢状态与瞬时事件；候选失败留队列，替换/退休/断连清队列，消费中退休丢剩余；`sync` 超额丢新 `sync` 并续收合法 roaming。

### 载具与投射物指派

**边界与权威**

`EntityModelInfoCapability` 独占模型、目录地址与变量覆盖。服务端 tick 按已发布目录复核普通指派（原 ID 留原样，跨 ID 留地址清覆盖，均缺清整项）；Intrinsic 不问 grant；显式指派在目录已移而原玩家未恢复 tick 时承接原玩家已提交地址。

**结果与保证**

每次追踪安排快照，发送读仍在追踪实体最新整值（含撤销），握手借宿主表补发；共用连接 FIFO，容量恢复由连接推进（不依赖 tick）；客户端不回写权威。

**所有权与时序**

因 Forge `StartTracking` 晚于生成 bundle，新追踪在 bundle 前发控制记录，客户端紧邻生成/移除包同执行器开关配对；业务消息等控制记录主线程完成，移除后迟到消息按配对标识丢弃（防 ID/UUID 复用）。`ClientPlayerStateOwner` 生成前留配对最新快照，加入绑实体，取消/移除/卸载/断连结束配对，失败交回宿主。模型与覆盖绑同次安装，等新模型留旧覆盖；`ACTIVE` 按目录与许可解析，`DECLINE` 许可允许时按本地目录解析。

## 设计取舍

- **单份选择聚合**：省跨负责方窗口协调与异步布局等待。
- **借用宿主追踪关系**：握手枚举已有追踪，连接仅存交付状态与配对标识，发送前复核。
- **有界等待序列与最新网络状态分离**：保安装前交错语义、仅合相邻 roaming，防脚本副作用污染重装基线。

## 实现与验证入口

| 关注点 | 代码入口 |
|---|---|
| 权威与准入 | `ModelInfoCapability`、`EntityModelInfoCapability`、`ModelSelectionService`、`PlayerStateHandler` |
| 追踪与广播 | `ServerModelService`、`SessionProtocolHandler`、`GameTrackingView`、`ModelInfoSyncAssembler` |
| 提交与上报 | `ClientSelectionOwner`、`SelectionTransportPort`、`LocalPlayerStateReporter`、`PlayerStateReportPlanner` |
| 编解码与重放 | `SelectionCodec`、`RoamingDictionary`、`RoamingProjection`、`ClientRoamingSession`、`PendingRemoteReplay` |
| 路由与非玩家 | `ClientPlayerStateOwner`、`MinecraftStateHandler`、`ServerDrivenPlayerPropertiesTracker` |
| 验证 | [支持状态](../../status/support-and-verification.md) |
