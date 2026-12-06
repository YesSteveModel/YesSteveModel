# 客户端选择与 Roaming

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

从玩家意图与目录资格建立当前选择、有效 `MAIN` Roaming 字典与初值及唯一可上报生产者。实体安装独立推进，联机权威与强制默认归[玩家状态协议](../../network/player-state.md#选择请求与处置)。

## Seam Contract

### 前置条件与输入

#### 选模准备

按当前连接、发布身份、精确容器与纹理定目标；有效 `MAIN` 字典（[协议规则](../../../standards/protocol-v1/README.md#选择授权与状态顺序)）超 64 项准备期拒绝。

- **共享冷却**：普通选择、兼容换纹理、当前目标 clear 与 Local 恢复共用剩余冷却（基准取上一意图接纳与上次提交较晚者）。精确 FULL Ready 直提，本地补 300 ms、远端补 700 ms；同目标重击沿用基准，取代旧意图推基准；intrinsic 免等并留基准。
- **初值准备（Local/联机共用）**：当前 clear 产可持久 `+0.0`；兼容重选先汇合旧求值取内存快照；其余异步恢复偏好，字段不兼容或查败用临时零值并撤持久化资格（[偏好恢复](../storage/preferences.md#偏好读写与首次继承)）。
- **纹理与 Local 恢复**：卡片读纹理偏好并在提交前核属 player target；纹理页显式纹理提交后入队存。Local 按账号偏好与同一快照先查原 ID 再查完整地址，目录更新重判保留意图，仅主动选择或跨 ID 恢复回写完整地址（回退见[选择规则](../../../product-decisions/decisions/selection-and-attribution.md#bcgui-selects-available-model)）。

### 结果与保证

首次副作用前复核连接、操作、目录成员、切模开关与权限；同主线程写窗口退休旧生产者、提交选择与偏好 scope、交实体安装意图并试发联机请求。当前与历史 clear 均入 FIFO，后续写入排其后；兼容换纹理沿用原生产者与 scope。

#### 本人指派

联机先匹配本人实例再比已见序号与最近成功交传输的主动完整请求。接纳后清基准、记服务端目标并结前操作上报资格；等 metadata 与初值就绪后写窗口复核提交（不受切模开关与 30 秒期限约束）。合法旧安装可续显至新安装就绪（旧输出不入新生产者）；强制默认当窗口采受管 intrinsic；失权或激活失败本机降级但留权威目标，不写 Local 偏好。

#### 选择反馈

主动选择 30 秒期限覆盖激活、恢复与安装，提交前超时作废；本人指派超时仅停显示等待。左侧角色名仅观真实玩家匹配 FULL 安装；反馈结束已提交选择仍生效（纹理页另核资格，[页面导航](../../client-presentation/overview.md#选择与资源需求)）。`FP_ARM` 进 FULL 准备计入总数，合入超 64 项按内容失败结安装等待，已提交选择与 scope 仍有效。

### 所有权与时序

`ClientSessionScope` 结束退休选择、生产者与待采用结果；连接、账号、权威或联机本人实例更换时冷却同退；关页仅结页面需求。新指派或获准主动选择取代未决操作。

## 设计取舍

选模仅依赖 Manifest 免普通 chunk I/O，不阻塞提交；代价是 FULL 可能后置失败，由[实体安装](../../animation/entity-lifecycle.md#模型使用与完整安装)定保留旧表现或降级。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ClientSelectionOwner` | 编排主动选择、本人指派、偏好 scope 与 30 秒反馈 |
| `DefaultAnimationRuntime` / `LocalPlayerStateReporter` | 常驻借用集；经当前业务连接端口上报状态 |
| `EntityModelDemand` | 按选择与安装状态推进资源与接管 |

验证见[模型管理验证](../../../verification/model-management.md)与[玩家状态网络](../../../verification/player-state-network.md)。
