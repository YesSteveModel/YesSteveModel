# 客户端模型需求

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

将页面浏览、悬停/聚焦与世界实体的持续展示意图转为资源请求，并向接收实体交接独立 `lease`。选模事务、偏好与上报归[选择与 Roaming](../selection/overview.md)。

## Seam Contract

- 页面与交互启动本地/联网工作的门槛：[连续意图与工作准入](#连续意图与工作准入)
- Ready 资源交接与 Busy/取消归还：[用途准备与安装交接](#用途准备与安装交接)
- 卡片停用、交互替换、换页与关闭范围：[需求取消与失败归属](#需求取消与失败归属)

### 共同规则

适用范围：“连续意图与工作准入”和“用途准备与安装交接”。

细化[新使用接纳与独立保留](../overview.md#新使用接纳与独立保留)；权限归[sessions](../sessions/overview.md#新使用资格)，准备归[client resources](../client-resources/overview.md#seam-contract)，安装归[实体生命周期](../../animation/entity-lifecycle.md)，缩略图批次归[客户端展示](../../client-presentation/overview.md#seam-contract)。

```mermaid
flowchart LR
    Page["页面持续意图"] --> Admission["READY / OFFLINE / ONLINE 上限"]
    Hover["已接纳 hover：GUI 用途"] --> Purpose["用途准备 / anchor"]
    Selection["生效选择"] --> Entity["实体独立需求 / FULL"]
    Admission --> Purpose
    Purpose --> Receiver["接收者先取得独立 lease"]
    Receiver --> Install["世界本体机会 / GUI 帧任务"]
    Install -- "安装交付" --> Release["来源用途释放 anchor"]
    Authority["当前目录权威"] --> Entity
    Entity --> Purpose
```

客户端服务拥有各分页 `PageScope`（不持 `Screen`）；登记、快照遍历与关闭由主线程执行，后台帧任务仅更新获准私有安装，记账与 lease 归还在帧汇合后发布。

#### 需求取消与失败归属

- 卡片移出视野/失资格：仅结该卡安装、私有态与图片引用，同页已接纳准备留页面。
- 新 hover/focus 获准：仅替旧交互准备。
- 翻页/离页/内容变更关旧 `PageScope`：先停接纳，已派发帧任务用冻结输入汇合后再解绑并还 `lease`（单任务错亦须完成同伴汇合）；纹理页翻页仅还上页未交付需求，缩略图由整张界面持有。

### 连续意图与工作准入

**前置条件与输入**

#### 连续准入

三档上限：`READY`、`OFFLINE`、`ONLINE`。停留门槛过滤快翻：首开或慢翻（上页 > 700 ms）立即放开；快翻（≤ 700 ms）满 300 ms 放 `OFFLINE`、满 700 ms 放 `ONLINE`（同起点不叠加；内容不变的 init/resize 不重置，成员/页码/内容变重置）。

- **模型列表与纹理页**：eager 模式可见卡为默认贴图建 `OFFLINE` GUI 准备并跳独立 preview；纹理页接管中央 FULL 后按三档为分页候选建 GUI target，换贴图独立取 FULL；hover 需同满足持续资格与本地门槛，移出清计时；显式选择走[独立冷却](../selection/overview.md#选模准备)。
- **世界观察者**：远端玩家/载具/投射物共用与本人选模相同的剩余冷却（首次目标与精确 Ready 直放；冷却期仅查 Ready，远端磁盘齐全亦按 700 ms；intrinsic 与暂缺保上次普通基准）。

### 用途准备与安装交接

**前置条件与输入**

#### 用途准备与独立接收

真实玩家按 FULL 与真实主体特化取资源，GUI Ready 不替 FULL；binding 消费 `lease` 对应用途。

**结果与保证**

接收实体先取独立 `lease`，来源再放 anchor（确保 unused=0 时仍有持有者）。Catalog 条目消失不自动停世界合法旧安装；渲染帧 Ready-only 查询可发现 tick 间新 Ready，未命中不降上限不撤 Pending。

**所有权与时序**

页面至多留一个已接纳 GUI hover；替换先取新再还旧。
- **GUI 帧交接**：帧 owner 获名额领严格 `lease`，来源 anchor 留至安装或用途结束，未提交领取由帧 owner 关，安装交 binding，汇合确认使用。
- **世界实体安装**：tick 推准备留 anchor，主线程本体更新机会领最新精确 Ready，帧写窗口确认交付；Pending 耗当次机会，合法旧安装续跑（[安装接纳与 Busy](../../animation/entity-lifecycle.md#安装接纳与-busy) · [远端统计](../storage/overview.md#remote-使用事件)）。

**失败与拒收**

Busy 保 anchor 与放行上限；确定性内容错与暂态错隔离，离线未命中仅结本次探测。`OFFLINE → ONLINE` 复核权限后可补一次联网（含共享 Flight 撤传输期晚到在线者遇离线损坏）。

## 设计取舍

共用页面作用域使卡片滚出后复用准备、纹理页同批复用缩略图；停留门槛过滤快翻加载，代价是翻页内容延后呈现。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ClientDemandCoordinator` | 页面与实体准入；真实玩家走本地玩家队列，hover/GUI 走后台队列（[调度](../../runtime/overview.md#客户端资源调度)） |
| `PageScope` / `EntityModelDemand` | 当帧策略、Ready anchor 与帧汇合释放；选择派生候选与安装交付确认 |
| `ClientPreviewGenerator` | 独立有界队列推进非 eager 补图 |
