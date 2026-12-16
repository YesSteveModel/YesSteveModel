# 客户端模型资源

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

负责共享准备、Ready target 发布与消费者 `lease` 管理：申请即返独立 `lease`，未就绪由去重 Pending Flight 后台备几何、动画与声音首块，渲染线程交接纹理后发布 Ready。必需默认模型见[Intrinsic default](default-model.md#seam-contract)。

## Seam Contract

### 边界与权威

细化[发布与使用的独立终点](../overview.md#发布与使用的独立终点)，管共享准备、Pending Flight、Ready target 与 `lease`；必需默认模型启动前全量驻留。

### 前置条件与输入

#### 用途与派生物

稳定键含发布角色、精确内容、target、用途、profile 与真实 `Class` 主体特化；持久化另受存储区域约束，切区不入旧区工作。普通 GUI 内存解释、FULL 走 AOT 不互借；intrinsic 与中央预览用 FULL；几何/动画/AOT store 按 `CacheRegion` 持有（[派生物](../storage/derived-artifacts.md#seam-contract)）。冷 FULL 核自身 `MAIN` 与 Manifest，热 FULL 核布局与合入默认后的字典（失配走冷），均验 `MAIN`+`FP_ARM` 总数。启动锁 Oculus 适配：成功则基础纹理与声明 PBR 均为必需，否则仅基础；几何烘焙仍读原 PBR 标记。

#### 申请与观察

接纳发独立 `lease`（`Pending`/`Ready`/`Missing`/`Failed`/`Ended`）：`READY` 仅查已发布，`OFFLINE` 许本地探测构建，`ONLINE` 许联网补块；提权先取新再还旧。

### 结果与保证

```mermaid
flowchart LR
    Request["合资格 acquire"] --> Lease["独立消费者 lease"]
    Lease -->|尚未就绪| Pending["精确匹配的 Pending Flight"]
    Pending --> Prepared["独立输入与用途准备"]
    Prepared --> Candidate["native / animation 完整候选"]
    Candidate --> Base["TextureManager 接管基础映射"]
    Base -->|联动可用| Holder["核对 Oculus holder 接管所选组件"]
    Base -->|联动不可用| Ready["与当前状态精确匹配的 Ready"]
    Holder --> Ready
    Ready -->|同一 lease 观察状态| Lease
    Lease --> Install["Animation：候选安装"]
    Pending -- "最后一个 interest 退出" --> Cancel["撤销命中资格；请求对应传输取消"]
    Ready --> Retention["unused 保留引用"]
    Retention -- "淘汰只撤本引用" --> Cleanup["最后保留结束后清理"]
```

#### Ready 与宿主交接

后台交 pre-Ready 候选，渲染线程 `TextureManager` 登记基础名，Oculus 可用时按 GL ID 核对 holder 接管所选 PBR 后发布 Ready。任一步败拒候选保旧 Ready：部分采用回滚注销基础映射触宿主清已接管组件，候选关余下独占对象并删 GL ID。Ready 与实体安装独立，安装败/Busy 不反写 Ready（[实体生命周期](../../animation/entity-lifecycle.md)）。选模 Ready 查询不改 unused 序；严格领取复核资格签 `lease`，`isCurrent` 核资格/表示/区域/纹理。

### 所有权与时序

Pending `lease` 持 interest，Ready `lease` 强持资源；接收者采用后至多调一次 `recordDelivery()`（[远端统计](../storage/overview.md#remote-使用事件)）。Pending 按 `FlightKey(ReadyKey, workOwner)` 去重：本地探测/构建期后到 `ONLINE` 可提权，传输期最后在线 interest 退出即撤传输，末 interest 退出撤命中资格，结束按对象身份移除再公开；同角色共享准备服务多纹理（各持 pin）。异步读/准备/构建各留 `PreparationInputs`（拒收立还，取消等 worker 退出）；`ResidentImages` 复核成员，`CustomTexture` 同步借用像素，末引用与借用结束立关解码缓冲，关服务撤新借用并等活动借用归还。

#### 固定内容与预览

普通预览领精确 GUI `lease`；未发布内容、导出（仅借精确 Ready）与管理补图（仅用传入 fetcher）走独立工作身份与固定输入，不回填 Catalog、不进 unused 缓存，游离候选由资源方清理。

#### 玩家物理绑定

玩家 FULL 目标的 `main` 首次烘焙成功后，准备方按实际骨序编译物理绑定。后续纹理复借时逐槽核对骨名与数量，失配拒绝该候选。目标整体借出绑定、对应 MAIN 的安装与采样计划，以及准入前已验证的 ModelData 逻辑块摘要。准入可归一化旋转，重编码后的字节不能代替原始摘要。

无物理定义或无需玩家物理的目标不带绑定。没有初值计划时直接借出固定资产，有初值计划时借出模板。两者在建世界前均可读取骨序与写回槽。[安装](../../animation/entity-lifecycle.md#世界玩家视觉物理)独占由模板解析的配置，共享准备不持有任何玩家的参数结果。构建取消或发布失败只归还本候选的 pin，末份 pin 归还时准备方关闭[固定资产或模板](../../native-runtime/overview.md#视觉物理资产与实体世界)。

#### 动画资源所有权与退休

根 `AnimationStore` 是解释与 AOT 共享资源的唯一关闭入口（同模型多纹理共享，GUI/FULL、main/arm 隔离；实体仅执行借用；Controller 缓存仅存派生状态不记失败不持关闭权，判函数缺失核完整范围）。单向退休 `OPEN → RETIRING → CLOSED`：末 pin 释或构造败 `close()` 幂等封新使用，有活动保护立返，末归还保护者同步执行唯一清理（锁外 I/O，异常仍进 `CLOSED` 并传播）；[JVM 退出](../../runtime/overview.md#jvm-进程退出)直接放弃。

#### 引用撤销与物理关闭

消费者取得 Ready target 后，未关闭的 `ResourceLease` 强持该目标。目录替换、缓存淘汰或其他消费者归还自己的 lease，都不能销毁它及其持有的模型几何、动画和纹理资源。`isCurrent` 判断能否按当前请求再次交付，资格变化不会销毁已接纳的资源。Pending 只保留准备需求。[音频播放与读取](../audio/overview.md#播放接纳与顺序读取)有独立寿命。

1. 关 `ResourceLease`，末消费者退出后普通 target 移入 unused（必需 default 与固定输入不入）。
2. unused 超 `ModelRetentionCount`（0 表不留，不含 active/`lease`）仅撤缓存强引用，裸引用续保活。
3. target 不可达时 `Cleaner` 投递渲染线程注销 `PublishedTextureBinding` 基础名，触 `TextureManager` 与 Oculus 释纹理。
4. 共享 `GeoModel`（共享后 `NativeBakedModel.close` 拒直毁，仅未共享前败可回滚）、`SharedBuffer` 与 `AnimationStore` pin 随末强引用经幂等 `Cleaner` 回收。

迟到未采用候选在交接处显式关闭；预热见[一次性预热](../../runtime/overview.md#启动模型一次性预热)。

### 失败与拒收

资源准备失败由加载方按 `RESOURCE` 开关报告。诊断优先采用请求所见的目录路径，游离读取沿用固定输入的来源路径。路径不参与内容身份、失败复用或缓存失效，复用现有对象后日志可能保留准备时的路径。

安装被拒或模型使用降级始终报告 ERROR。首次确认降级时立即记录，聊天通知延迟汇总影响，不含路径和异常详情。恢复可以撤销待发通知，已记录的降级仍可查。取消沿用原来的控制流，日志与 HUD 都不参与降级判断。

#### 取得失败与纹理回退

失败/取消 Flight 立移出可命中集。普通与 intrinsic 失败隔离；内容错/暂态错/OOM 分离。空纹理取默认名或首项；显式名须目标声明（选模/卡片/纹理页报未命中，普通实体 FULL 与主菜单预热可回退默认并留原选择）。无纹理 non-player 恢复宿主；玩家缺纹理由 M1 拒。

### 证据与依赖

依赖[新使用资格](../sessions/overview.md#新使用资格)与[实体安装](../../animation/entity-lifecycle.md#模型使用与完整安装)；验证见[模型管理验证](../../../verification/model-management.md)。

## 设计取舍

独立 interest 与 Ready 引用许消费者各释 `lease`；PBR 整体就绪免后补；代价是短时驻留候选且共享资源无同步回收硬时限。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ModelRenderTargetCache` / `PreparedTargetCache` | Flight 去重/提权、unused（`ModelRetentionCount`）与共享准备 pin |
| `ModelRenderTargetLoader` / `RegionalBakeStores` | 锁 PBR 与区域，持区域几何/动画/AOT store |
| `PreparedPhysics` / `ModelRenderTarget.Physics` | 共享绑定、骨序核对和目标借用 |
| `HostTexturePublisher` / `CustomPBRTextureSet` | 渲染线程基础注册、Oculus holder 核对与回滚 |
| `AnimationStore` / `ResidentImages` / `StartupModelWarmup` | 动画唯一退休；像素借用；启动一次性 Offline FULL 预热 |
