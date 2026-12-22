# 模型领域会话

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

维护目录权威、使用权限、远端条目激活与客户端唯一目录投影：服务端合并本地目录与配置策略推送各玩家权威目录与授权；客户端按本地/联机切换目录、逐项激活远端条目，并为新资源申请、选择与预览观察提供门禁。

## Seam Contract

- 目录权威与远端条目激活：[目录权威与内容激活](#目录权威与内容激活)
- 配置与本地目录串行合并：[配置与目录发布](#配置与目录发布)
- 权限对新使用与选择的影响：[新使用与选择资格](#新使用与选择资格)
- 缺图观察与管理补图资格：[成员观察与管理提交](#成员观察与管理提交)

### 共同规则

适用范围：“目录权威与内容激活”“新使用与选择资格”和“成员观察与管理提交”。细化[发布与使用的独立终点](../overview.md#发布与使用的独立终点)；授权见[模型授权](../../../product-decisions/decisions/model-authorization.md)，传输撤销见[连接撤销交接](../../network/overview.md#连接撤销交接)。

```mermaid
flowchart LR
    Server["服务端已提交权威"] --> Notify["尽力通知 full / delta"]
    Notify --> Transfer["Forge 校验并重组分片"]
    Transfer --> Candidate["会话按当前基线构造候选"]
    Candidate --> Publication["原子切换 publication"]
    Publication --> Activation["逐 entry 激活"]
    Local["本地来源证明"] --> Activation
    Exact["精确缓存 / 服务端 metadata"] --> Activation
    Activation --> Ready["可消费的 Ready content"]
    Publication -. "使用权限" .-> Acquire["新 acquire / 新声音读取"]
    Selection["独立 player-state 选择"] --> Consumer["实体当前指派"]
    Ready --> Consumer
```

服务端主线程单线写各玩家会话 catalog/grants/策略；客户端 `ClientSessionScope` 绑精确 `Connection` 更新远端 publication 与激活（进程本地 Catalog 照常更新），帧读者走[共享事实读写窗口](../../integration/overview.md#共享事实读写窗口)。客户端五态：`Local`/`Negotiating`/`Active`/`Default Only`/`Closed`（进远端先清普通视图仅留 intrinsic）。断连或换连同步封口原作用域并撤入站、激活、传输、选择、需求与音频，退回主菜单写窗口采最新本地快照；服务端封口先拒新请求 → 停传输 → 撤引用。

### 目录权威与内容激活

**前置条件与输入**

远端激活六级：① 已激活精确；② 本地目录精确；③ 已激活本地同 `ModelId`；④ 本地索引其余同模型候选；⑤ 远端精确缓存；⑥ 服务端 metadata 前缀。仅 `hash:` 且具本地证明走 ③④，命名跳过；损坏试下一候选，暂态错留原源；最终内容沿自身来源与区域绑定，不改 publication。

**结果与保证**

#### 配置与目录发布

`RESTRICTED_MODEL_LIST` 按 `path:`/`id:` 区分大小写划定普通模型的 `public`/`auth`（builtin 独立，intrinsic 不参与）；旧 auth 指令与重载默认 auth 参数已移除。`ServerConfigSpec` 在 Forge 纠错前接纳原始受限候选，区分解析失败与缺省、非法不修正；配置重载校验失败保留上次有效策略，启动无有效配置前仅发布 builtin 与 intrinsic。服务端主线程串行合并配置与本地目录并更新各玩家权威目录，玩家在服务端 tick 消费（显式撤权直处置失格选择，[选择处置](../../network/player-state.md#选择请求与处置)）；管理强制指派 `auth` 模型须先显式授予普通 grant，无 `ignore_auth` 绕过。

#### 权威提交与通知

服务端先提交权威再通知发送方（新请求立见），发送方以末次完整入队视图为基线合并推送，分片永久失败结会话（[事实提交](../../network/overview.md#事实提交与通知)）。目录入队后本人处置与待补追踪快照轮用 FIFO（每连仅留一项本人处置）。`ACTIVE` 在条目发运行许可，`DECLINE` 单发按 `ModelId` 索引许可（仅服务端指派非玩家）。客户端写窗口核对目录与默认动画后原子替 publication（[Protocol V1](../../../standards/protocol-v1/README.md)）；仅激活 `Ready` 进可消费目录。

**所有权与时序**

精确容器身份与发布位置未变时保留原 `Ready` 或 `Failed`；仅改分类、授权或运行权限时，已就绪记录与在途结果均采新权限并保原来源、区域与成员身份；其他成员变化可重启整批在途激活。

**失败与拒收**

#### 失败与恢复资格

无效 full 或语义无效 delta 结远端会话并降 `Default Only`（不断连不清指派）；合法但与本地 baseline 不兼容 delta 丢弃保原权威。激活失败分内容损坏与暂态错（`NOT_FOUND`/`BUSY`/`UNAVAILABLE` 不固化损坏）；仅显式 retry/reload 或内容、权限、连接、宿主能力变化重获重试资格。

### 新使用与选择资格

**边界与权威**

选择独立于安装，主动选择须带[完整初值](../../network/player-state.md#选择请求与处置)。`builtin_default` 专指 required intrinsic，`model_hash` 始终指普通模型；选择与 Roaming 按角色隔离。

**前置条件与输入**

#### 新使用资格

每次新申请、命中缓存与新音频播放均复核当前资格。命令与选择共用 `ModelSelector`：
- **命令选择器语法**：单模型 set、export、玩家 grant 与 roaming 清除共用路径或 `id:<完整 ModelId>`；相对路径先对全部已发布位置判唯一再查权限，歧义要求完整地址；非法 `id:` 不回退路径、不自动选最新版；set/export/纹理补全要求当前模型，roaming 清除允许历史 ID；保留地址 `default` 仅用于 intrinsic 选择与清除；执行与补全同解（未加引号留 `/@+:`，含空格须双引号）。

**结果与保证**

权限变化保留内容身份与已接纳获取。会话登记普通世界安装（`ACTIVE` 记本人与受管实体，`DECLINE` 记服务端指派非玩家）：实际安装或当前请求任一模型被明确拒绝或连接结束即永久撤销，单纯移除成员保原安装至换目标或结束（[安装与退役](../../animation/entity-lifecycle.md#模型使用与完整安装)）。登记推迟至帧读者退出时，先发生的[特效交付](../../animation/entity-lifecycle.md#世界特效交接)与后登记共享同一份只读撤权状态（含登记当下已拒绝情形），双向均不要求连接存实体回调。

取得实际表示后，客户端用该表示最大纹理边长与本机上限判新渲染资格（超限拒整模型含未选皮肤），设备拒绝保留 `Ready` 元数据不续探候选，限额恢复可直接复用且独立图仍可按权限读，限额变化不触会话撤权。

**失败与拒收**

权限不足不记内容损坏，恢复后可继续。

### 成员观察与管理提交

**边界与权威**

`MemberIncarnation` 标成员接纳，独立 `PreviewRevision` 标缺图观察版本，图片变仅过期缺图不影响内容资格。

**前置条件与输入**

先探本地图再按 `(MemberIncarnation, PreviewRevision)` 判缺图，交付前复核成员、内容与用途；独立图收 `ABSENT` 或解码拒时原会话写窗口复核 `PreviewRevision` 记缺图；管理补图在原会话与原成员入口复核持久化资格（[图片提交](../storage/overview.md#独立图片与提交资格)）。

**结果与保证**

收 `PreviewAvailable` 仅推 `PreviewRevision`；管理补图持久成后通知败不回滚。

**所有权与时序**

无关更新保缺图观察；成员移除重加、换表示、收可读通知或会话结束使旧 token 失效（关页不清）。

**失败与拒收**

成员移除重加后旧请求不会借新成员发布；取消、替换或封口会拒收旧补图提交。

## 设计取舍

服务端即时提交、客户端收完整通知后采用；背压期允许短时视图差，新追踪快照等依赖许可入队后再发。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ServerModelSession` / `RestrictedModelPolicy` | 服务端玩家目录权威、受限策略合并与授权推送 |
| `ClientModelSession` / `ClientCatalogProjection` | 客户端唯一目录投影、成员代次与 `PreviewRevision` |
| `RemoteCatalogActivation` / `ClientCatalogSnapshot` / `ModelSelector` | 远端六级激活、新使用门禁与命令选择器解析 |
