# 玩家状态契约

上级契约：[网络](overview.md#seam-contract)。

## 职责与边界

同步四类数据：完整模型选择、选择增量、实体状态增量与完整追踪快照。客户端持本地选择与生产者作用域；服务端独立准入并维护每玩家唯一当前选择。资源访问、完整安装与偏好持久化独立。

## Seam Contract

- 选择准备、本地提交与服务端准入：[选择请求与处置](#选择请求与处置)。
- 初值、变化增量与生产者资格：[表现报告与真实基线](#表现报告与真实基线)。
- 实体分流、追踪同步与瞬时事件：[权威更新与表现消费](#权威更新与表现消费)。
- 非玩家实体恢复、追踪与撤销：[载具与投射物指派](#载具与投射物指派)。

### 共同规则

适用范围：本页各项契约。

玩法与药水以服务端为准。`ModelInfoCapability` 独占已提交选择（模型身份、`long` intent、字典、roaming 值、纹理、轮盘动画）与恢复地址；`ServerModelSession` 持连接资格、目录、grant 与已见序号并只读借用选择。消息按当前 level 内 entity ID 解析主体，服务端结合对端与精确连接判上行资格（缺主体丢弃），客户端完整指派可待主体加入交付。[产品规则](../../product-decisions/decisions/player-state-sync.md)接受 best-effort 下的长期漂移。

### 选择请求与处置

**边界与权威**

客户端本地提交与服务端准入分别串行，细化[事实提交与通知](overview.md#事实提交与通知)。

**前置条件与输入**

业务握手授接纳资格。客户端用已发布目录与清单备普通模型字典与初值；本人接续仅推当前连接最新指派。见[选模准备](../model-management/selection/overview.md#选模准备)、[本人指派](../model-management/selection/overview.md#本人指派)。

**结果与保证**

客户端同主线程写窗口完成本地提交与一次完整 `SelectionChange` 发送；失败留本地选择，由后续意图或权威更新推进。

服务端入站核原连接、主体与本人实例后推已见正序号（换人后读出仍保原实例序号）；主动选择循[选择授权](../../product-decisions/decisions/model-authorization.md#bcselection-and-wheel-are-authorized)，接续须匹配当前模型与纹理，成功存新生产者、字典与初值并沿用恢复地址。权威处置形成时固定本人实例与已见序号。实体 tick 按“原 ID → 完整地址”消费目录处理读档与既有选择（跨 ID 采替代资格与纹理，旧纹理缺写空串取默认）；目录发布仅更新 tick 输入，追踪与脏广播直读最近提交，显式撤权独立处理。

**所有权与时序**

管理指派与目录恢复先提交无生产者外观（普通 ID 9 告观察者、ID 19 派本人），本人接续可晚于观察者。登录/respawn 划本人实例：服务端换人留外观、地址与 mandatory 并终结旧生产者（跨维同）；客户端应用宿主包后换代、取消旧准备并等新处置。连接级序号递增，本人比较仅用本实例已发主动完整请求。PENDING 与主动 DECLINE 跳过联机被动恢复；无通道玩家仅在 mandatory 适用时复核。握手先定目录与 grant 再处理原记录，底本不足确认缺失时保留原记录，仅对可接纳模型发初始指派。

**失败与拒收**

主动选择被拒、显式撤权或恢复无替代时，服务端提交无生产者 intrinsic default（观察者收普通 ID 9，本人收带顺序字段 ID 9）。客户端核本人实例与已见序号后退休原生产者、用受管 intrinsic 并接续；重生按继承外观补发新处置，旧实例请求与处置失效。[选择协议](../../standards/protocol-v1/README.md#选择授权与状态顺序)

**证据与依赖**

字段预算见[选择协议](../../standards/protocol-v1/README.md#选择授权与状态顺序)；候选与旧使用见[实体生命周期](../animation/entity-lifecycle.md#模型使用与完整安装)。

### 表现报告与真实基线

**边界与权威**

完整选择初值即状态起点；后续仅发变化增量，无选择窗口、首包 FULL 或周期 FULL。

**前置条件与输入**

roaming 为等长 `short[]`/`float[]`，[网络字典](../../standards/protocol-v1/README.md#选择授权与状态顺序)只覆盖本地有效布局的前 128 项。`SelectionCodec` 写前整批校验形状、唯一性、范围与浮点有限性（初值正零，有限浮点按 raw bits 含负零，校验后转 `short`）；完整下行自带字典可入队前解码，增量在负责方窗口借当前字典解码。本地上报作用域由 UUID、原会话、模型身份与本次操作限定，真实使用须匹配原操作、内容与安装资格（暂留 A 不借 B intent 也不写 B 偏好；未就绪仅交初值）；快捷键读当前安装，轮盘固定打开时实体与操作并跨子页沿用，停止与 `ysm.sync` 记来源待读窗口汇合复核后采用。

**结果与保证**

服务端仅对匹配当前 intent 且来自对应会话的增量更新聚合；切模关闭时上行普通增量改纹理则整包丢弃。`RoamingDictionary` 保声明顺序并在配对时固定 `wireId -> localId` 交集映射；增量只改写携带的字段。全量快照包含网络字典内所有值，包括未赋值字段的正零。远端安装的本地布局超过同步容量时，重复收到全量快照也只覆盖映射到的字段，保留其余脚本写入。其余布局沿用整域清零再写入的规则。

**所有权与时序**

reporter 发送前消费变化观测，原安装 barrier 内完成检查与编码；偏好受原 scope 限定，数组发布后只读；服务端不存历史字典或变更历史。

**失败与拒收**

编码/发送失败不恢复上报机会，通知失败不回滚聚合，偏好失败不回滚本地表现；无 ACK、重放或周期修复。

**证据与依赖**

偏好见[偏好契约](../model-management/storage/preferences.md#seam-contract)；运行时映射见[动画结果与保证](../animation/overview.md#结果与保证)。

### 权威更新与表现消费

**边界与权威**

客户端按角色分流：`LocalPlayer` 忽略常规选择、`SelectionStateSync`（含 `sync`）与 `EntityTrack` 回显，消费强制默认、`SelectionDirective`、`EntityStateSync` 与独立 flags；`RemotePlayer` 消费对应完整状态与增量。

**前置条件与输入**

完整选择发观察者（生产者可回显本人）；选择增量、实体增量与 flags 发观察者及本人；切模开关发全就绪连接；带顺序字段选择与 ID 19 仅发目标连接。开始追踪单播 `EntityTrack`（选择/实体全量/flags）；首次握手将自身全量/flags、server flags 与待发本人处置并入初始目录后同逻辑包，并借宿主追踪表补发远端 `EntityTrack`。

**结果与保证**

选择增量仅更新匹配当前 intent 状态；实体增量应用游戏输入与 effects 替换集；`EntityTrack` 写前整体验证三部分；独立实体 flags 须值体存在，server flags 为连接只读视图。诊断：整帧归 NETWORK，选择/安装归 ENTITY，其余表现归 ANIMATION。`ysm.sync` 本地借用结束后先跑本地 handler 再尽力上行；服务端核主体、选择与参数预算；远端安装前按当前选择暂存，匹配安装后按 roaming/`sync` 原交错顺序消费。首次事件遵循[安装初始化顺序](../animation/molang-runtime.md#调用许可与预算)，无需提前推进常规动画。`ConfigAction` 留共享语义身份校验。

**所有权与时序**

状态、目录与资源共用连接 FIFO，目录全入队后交付依赖它的本人处置与追踪快照。客户端验线格式后在原连接主线程复核资格；登录/重生未完暂缓其后业务消息。`ClientPlayerStateOwner` 在当前 level 暂存待生成玩家最新选择与 `EntityTrack` 显示标志，加入交付，取消/离场/卸载/断连清理。

#### 远端安装等待与消费

在同一远端玩家上，连接归属、intent、模型和字典共同区分重复通知与新选择。[轮盘重选](../model-management/selection/overview.md#轮盘确认)即使纹理和全部值未变也会产生新操作，接管时重建动画和物理。采用前到达的合法播放增量可以更新完整选择给出的空播放初态。只改 Roaming 不重取已采用的物理初值，因此新追踪者可能先看到新尺寸。

`ClientRoamingSession` 持当前远端最新网络状态，用 `PendingRemoteReplay` 有界暂存安装前 full 基线、状态段与 `sync` 参数副本（最新状态与 full 基线为零初始化稠密数组；delta 段单记写入字段集防覆写前序 `sync`）；连接负责方计 `sync` 总容量，等待序列不持 packet/旧实例/lease（上限与顺序见[协议](../../standards/protocol-v1/README.md#远端安装前暂存与消费顺序)）。远端完整选型主线程先改目标，再同操作更新 Roaming/预算/队列，后登记需求或为无 holder 建 intrinsic；同选择重复 full 刷状态并留待消费 `sync`，切新操作或零 intent 接正 intent 还旧额度并建新基线（无生产者外观可暂留至新安装）。队列安装前归本次选择，消费时绑安装并在合法脚本窗口串行推进（`sync` handler 后应用下一状态段，停常规动画、新输入追尾、消费即释容量）；脚本副作用不写回最新网络状态，排空后亦不覆写运行时，重装无待消费事件直用最新网络状态。

**失败与拒收**

暂留旧模型无新资格；缺主体丢实体状态与瞬时事件；选择增量须实体与完整选择均接纳；缺 handler 或失败结束该事件；候选准备失败留队列；替换/退休/失效/断连清队列；消费中安装退休丢剩余项；容量不足丢新 `sync` 计数并续收合法 roaming。

**证据与依赖**

瞬时动作与 post-borrow 见[运行契约](../animation/molang-runtime.md#invocation-与效果)；发送终态见[网络](overview.md#传输接管与发送终态)。

### 载具与投射物指派

**边界与权威**

`EntityModelInfoCapability` 独占模型、目录地址与变量覆盖（指派/NBT/追踪/恢复共读）。服务端实体 tick 按已发布目录复核普通指派：原 ID 在留原样，跨 ID 留地址清覆盖，均缺清整项。Intrinsic 持续有效不问 grant；显式指派取当前目录地址（目录已移而原玩家未恢复 tick 时承接原玩家已提交地址）。

**结果与保证**

服务端为每次追踪安排[指派快照](../../standards/protocol-v1/README.md#载具与投射物指派)，发送时从仍在追踪实体读最新整值（含撤销），握手借宿主追踪表补发。指派与目录/许可共用连接 FIFO，容量恢复由连接推进，不依赖实体继续 tick；客户端结果不回写服务端权威。

**所有权与时序**

因 Forge `StartTracking` 晚于生成 bundle，新追踪在 bundle 前发控制记录，客户端紧邻生成/移除包在同执行器开关配对；后续入站业务消息等控制记录主线程处理完毕，移除后迟到消息按配对标识丢弃（ID/UUID 不变亦同）。`ClientPlayerStateOwner` 生成前仅留该配对最新快照，加入后绑实体；取消/移除/卸载/断连结束配对，业务会话失败已接管实体交回宿主。模型与变量覆盖绑同次安装，等新模型留旧变量；ACTIVE 按目录与许可取资源，DECLINE 许可允许时按本地目录解析。

## 设计取舍

- **单份选择聚合**：省跨负责方窗口协调与异步布局等待。
- **借用宿主追踪关系**：握手从宿主表枚举已有追踪，连接仅存交付状态与配对标识，发送前复核。
- **有界等待序列与最新网络状态分离**：留安装前交错语义、仅合相邻 roaming，防脚本副作用污染重装基线。

## 实现与验证入口

| 关注点 | 代码入口 |
|---|---|
| 权威与准入 | `ModelInfoCapability`、`EntityModelInfoCapability`、`ModelSelectionService`、`PlayerStateHandler` |
| 追踪与广播 | `ServerModelService`、`SessionProtocolHandler`、`GameTrackingView`、`ModelInfoSyncAssembler` |
| 提交与上报 | `ClientSelectionOwner`、`SelectionTransportPort`、`LocalPlayerStateReporter`、`PlayerStateReportPlanner` |
| 编解码与重放 | `SelectionCodec`、`RoamingDictionary`、`RoamingProjection`、`ClientRoamingSession`、`PendingRemoteReplay` |
| 路由与非玩家 | `ClientPlayerStateOwner`、`MinecraftStateHandler`、`ServerDrivenPlayerPropertiesTracker` |
| 验证 | [支持状态](../../status/support-and-verification.md) |
