# 客户端模型资源

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

每次申请返回独立的 `lease`。同一 Flight 的消费者共享准备与宿主交接。FULL 首次发布还要等[设备服务](../../rendering/overview.md#特效设备服务)完成该目标的静态特效准备。必需默认模型见[启动与驻留](default-model.md#seam-contract)。

## Seam Contract

### 边界与权威

细化[发布与使用的独立终点](../overview.md#发布与使用的独立终点)，管共享准备、Pending Flight、Ready target 与 `lease`；必需默认模型启动前全量驻留。

### 前置条件与输入

#### 用途与派生物

稳定键含发布角色、精确内容、target、用途、profile 与真实 `Class` 主体特化；持久化另受存储区域约束，切区不入旧区工作。普通 GUI 内存解释、FULL 走 AOT 不互借（intrinsic 与中央预览用 FULL）；几何、动画与 AOT store 按 `CacheRegion` 持有（[派生物](../storage/derived-artifacts.md#seam-contract)）。冷 FULL 核自身 `MAIN` 与 Manifest，热 FULL 核布局与合入默认后的字典（失配走冷），均验 `MAIN`+`FP_ARM` 总数。启动锁 Oculus 适配：可用则基础与声明 PBR 均必需，否则仅基础（几何烘焙仍读原 PBR 标记）。

#### 申请与观察

渲染申请先按当前成员与授权定真实表示，再核模型最长边与[客户端上限](../../runtime/overview.md#启动与进入世界)：超限拒整模型（含未选皮肤与其他目标，含 Ready 命中、离线预热与固定输入），相等可用；限额变化止不合格在途准备并在接受结果前复核交付资格，已借 `lease` 续保活，设备变化不记内容失败亦不撤会话权。接纳发独立 `lease`（`Pending`/`Ready`/`Missing`/`Failed`/`Ended`）：`READY` 仅查已发布，`OFFLINE` 许本地构建，`ONLINE` 许联网补块，提权先取新再还旧。

### 结果与保证

```mermaid
flowchart LR
    Request["合资格 acquire"] --> Lease["独立消费者 lease"]
    Lease -->|尚未就绪| Pending["精确匹配的 Pending Flight"]
    Pending --> Prepared["独立输入与用途准备"]
    Prepared --> Admit["校验声明、骨面和所需图像"]
    Admit -->|GUI| Build["基础纹理、几何与目标构建"]
    Admit -->|FULL| Device["本代静态特效结果齐备"]
    Device --> Build
    Build --> Candidate["复核 Flight 与发布资格"]
    Candidate -->|FULL 等待新代| Defer["保留候选，等整份结果再回原交付队列"]
    Defer --> Candidate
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

用途由申请决定。普通 GUI 仅校验特效输入，不申请运行资源。中央预览、菜单预热和远端申请的 FULL 与世界目标同样准备，开关、可见性和触发状态均不缩减依赖。设备对每个静态程序变体和图像表示给出可用或确定失败的结果，只有依赖失败项的路径停用。排队、暂时拒收和等待驱动时，整个目标保持 Pending。

设备完成后原 Flight 才续投基础构建，避免大量 Pending 目标在等待期间占用解码后的基础与 PBR 像素。交付前先在缓存锁外对齐实际 GL 上下文。即使纹理上限相同，换上下文也要重建整份结果。渲染线程复核同一 Flight、目录资格、纹理上限和设备结果，已有同键胜者则归还本候选。否则由 `TextureManager` 登记基础名，启用 Oculus 时按 GL ID 核对 holder 接管所选组件。插表前再次核对资格、实际上下文和接管前取得的完成代。回调中失去资格或换代使本次接管失效，撤销基础映射并由宿主和候选各自释放已取得的资源。

普通 GUI 只要发布基础纹理，同样在宿主接管前后核对设备。独立的宿主重载可早于下一帧，`ResourceTexture` 用当前设备上限决定模型纹理能否上传，重建前按[创建配对](../../rendering/effects-gl-state.md#设备与附件)归还旧名。异线程释放捕获原分配，重新上传即使复用原名也不会被旧回调删掉。作者头像仍随页面持有，基础纹理重建不会触发特效图上传。

重载后，已发布目标仍可按原规则交付有效的基础资源。设备从存活目标的静态输入重建，整份新结果可用前暂停该目标的特效。尚未发布的候选若在基础构建期间换代，仍由原 Flight 托管，恢复后再尝试发布。

### 所有权与时序

Pending `lease` 持 interest，Ready `lease` 强持资源；采用后至多调一次 `recordDelivery()`（[远端统计](../storage/overview.md#remote-使用事件)）。Pending 按 `FlightKey(ReadyKey, workOwner)` 去重：本地阶段后到 `ONLINE` 可提权，传输期末在线 interest 退出撤传输，末 interest 退出撤命中资格，结束按对象身份移除再公开；同角色共享准备服务多纹理（各持 pin）。异步准备留 `PreparationInputs`（拒收立还，取消等 worker 退出）；`ResidentImages` 复核成员、`CustomTexture` 同步借像素，末引用与借用结束立关解码缓冲，关服务撤新借用并等活动借用归还。

#### 固定内容与预览

普通预览领精确 GUI `lease`；未发布内容、导出（仅借精确 Ready）与管理补图（仅用传入 fetcher）走独立工作身份与固定输入，不回填 Catalog、不入 unused，游离候选由资源方清理。命中已有图像或可直接导出免渲染资格；缺图复核本机上限并在绘制前复核原 `lease` 交付资格。

#### 特效图像

自发光跟随实际皮肤，目标级图像随 MAIN 声明解析。准入时解码校验，留下脱离读窗口的编码源。运行时按精确容器、角色、编码内容与解释共享解码，`COLOR` 和 `DATA` 分别上传。最后一份待传表示读完或取消后即可归还像素。解码失败随共享图像保留。上传失败只约束本表示，最后一个目标与帧借用都归还后即清除，即使失败时未取得 GL 名。内置 Steve/Alex 使用外部皮肤时，缺少与目标同寿命的基础图使用权，跳过依赖它的效果。

等待设备、续投后台和交付候选期间，取消者只收回尚未领取的工作。已领取的工作在末次访问后归还输入和共享准备 pin。目录切区或撤权会取消不再合格的 Flight。首次发布后换代凭独立输入重建，持有目标不延长原[区域源码](../storage/derived-artifacts.md#特效阶段源码)的读写资格。

#### 玩家物理绑定

玩家 FULL 的 `main` 首次烘焙后按实际骨序编译物理绑定（后续纹理复借逐槽核骨名与数量，失配拒候选），整体借出绑定、MAIN 安装/采样计划与准入前原始 ModelData 逻辑块摘要（归一化重编码不可替代）。无初值计划借固定资产，有初值计划借模板；[安装](../../animation/entity-lifecycle.md#世界玩家视觉物理)独占解析后配置，共享准备不持玩家结果；末 pin 归还由准备方关[固定资产或模板](../../native-runtime/overview.md#视觉物理资产与实体世界)。

#### 动画资源所有权与退休

根 `AnimationStore` 为解释与 AOT 共享资源的唯一关闭入口（同模型多纹理共享，GUI/FULL、main/arm 隔离；Controller 缓存不持关闭权）。单向退休 `OPEN → RETIRING → CLOSED`：末 pin 释或构造败 `close()` 幂等封新使用，有活动保护立返，末归还保护者同步执行唯一清理（锁外 I/O，异常仍进 `CLOSED` 并传播）；[JVM 退出](../../runtime/overview.md#jvm-进程退出)直接放弃。

#### 引用撤销与物理关闭

未关 `ResourceLease` 强持 Ready target，Catalog 替换、淘汰或他方还 `lease` 均不销毁；`isCurrent` 仅判再交付资格。普通与常驻 FULL 安装可在原 `lease` 开放时为同一目标增持帧引用（复用原计数与归还路径，不重查不重复交付；安装撤销后仅保活不授权新消费；预览与游离目标不可转交）。[音频](../audio/overview.md#播放接纳与顺序读取)独立寿命。物理回收四步：

1. 关 `ResourceLease`，末消费者退出后普通 target 入 unused（必需 default 与固定输入不入）。
2. unused 超 `ModelRetentionCount`（0 不留，不含 active/`lease`）仅撤缓存强引用，裸引用续保活。
3. target 不可达时 `Cleaner` 归还该目标的特效引用，并投递渲染线程注销基础名。活跃、闲置和常驻目标同样保留引用。末个相关目标退出后，作者程序和图像逐项回收，固定内建程序的[已结算结果](../../rendering/overview.md#特效设备服务)归设备代持有，仍在使用的后台缓冲和帧借用各等自己的末读。
4. 共享 `GeoModel`（共享后 `NativeBakedModel.close` 拒直毁，仅未共享前败可回滚）、`SharedBuffer` 与 `AnimationStore` pin 随末强引用经幂等 `Cleaner` 回收。

迟到未采用候选于交接处显式关闭；预热见[一次性预热](../../runtime/overview.md#启动模型一次性预热)。

### 失败与拒收

失败或取消 Flight 立移出可命中集；普通与 intrinsic 隔离，内容错、暂态错与 OOM 分离。加载诊断按请求目录路径记录（路径不参与身份或失效）；确认降级必记 ERROR 并聚合通知（不含路径与异常详情），日志与 HUD 不参与降级判断。空纹理取默认或首项；显式名须目标声明（选模/卡片/纹理页报未命中，普通实体 FULL 与主菜单预热可回退默认并留原选择）；无纹理 non-player 恢复宿主，玩家缺纹理由 M1 拒。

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
| `EffectResources` / `EffectImages` / `GlEffectTextures` | 目标持有的设备结果、编码图像与跨目标共享 |
| `AnimationStore` / `ResidentImages` / `StartupModelWarmup` | 动画唯一退休；像素借用；启动一次性 Offline FULL 预热 |
