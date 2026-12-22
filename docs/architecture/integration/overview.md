# 游戏与扩展接入

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

接入层衔接宿主（Minecraft 1.20.1 / Forge 47.4）与 YSM 领域模块，转交实体、事件、组件与绘制上下文并负责扩展声明发布；跨版本、加载器或可选模组须重核宿主前提。

## Seam Contract

- 扩展接纳与声明冻结：[扩展发布](#扩展接纳与声明发布)。
- 宿主输入与 draw 借用：[输入与绘制](#宿主输入与绘制借用)。
- 连接、实体、reload 与停止事实：[换代与结束](#宿主换代重载与结束)。

### 共同规则

适用范围：本页三项交接。

接入层不常驻领域全局实例：setup 建绑定，`entity capability` 关联负责方，draw hook 仅借用当次上下文；扩展全局声明资格独立于实体安装。普通接入或可选模组故障按[普通失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)降级，Required default 与 fallback `VertexConsumer` 例外不外扩。

```mermaid
flowchart LR
    Host["Minecraft / Forge"] -->|事件与输入| Adapter["宿主 adapter"]
    Adapter -->|领域意图| Owner["模型 / 动画 / 网络 owner"]
    Owner -->|当次有效输出| Draw["draw hook"]
    Host -->|本次借用| Draw
    Draw -->|消费成功后取消对应默认绘制| Host
    Scan["同源 metadata"] -->|资格检查| Gate["扩展接纳"]
    Gate -->|全部类判定后冻结| Registry["声明 registry"]
    Registry -->|绑定独立 installation| Owner
```

### 扩展接纳与声明发布

**前置条件与输入**

装载拆分资格判定与类加载，加载前仅读来源 mod 集、类名与同源元数据，防故障类静态初始化：声明 `modId` 须属来源 mod 集；`auto` 走 CLIENT checker，`manual` 验同源唯一票据（未交/重复/双路/迟到均拒，不直收 `Class`）；同验证 `modId` 可合并 namespace，异 mod 或跨类同 symbol（含 builtin）一次拒收全部冲突端点，不重选赢家。

**结果与保证**

按 `来源与依赖 → 前检 → 全候选冲突拒收 → 类解析/绑定/初始化 → 一次冻结不可变 registry` 推进（无占位/fallback），同次派生普通与 intrinsic 视图。编译期 checker 仅查格式与基本依赖，方法/helper 可见性、linkage 与 `SubjectBinding` 约束在绑定期核验（[作者声明](../animation/molang-declarations.md)）。组件实例按 `(声明类, 实体安装)` 隔离，局部故障不撤全局资格。

**失败与拒收**

#### 失败隔离与声明寿命

可选事件 handler 在 `FMLLoadCompleteEvent` 收集，构造前验版本兼容（告警不阻断）；注册失败对原总线同实例 `unregister` 回滚（回滚失败附加异常标残留）。可选模组适配的 checker/linkage 故障与 YSM 绘制/consumer 异常传播隔离（[注册回滚](../../status/known-issues/integration.md#可选-handler-注册回滚)）。

### 宿主输入与绘制借用

**前置条件与输入**

| 宿主事实 | YSM 接入边界 |
|---|---|
| 客户端 game/tick/render 共 Render thread；集成服独立 Server thread | 按负责方窗口访问；禁以 `Dist.CLIENT` 推逻辑客户端 |
| Setup 事件并行派发 | 游戏线程初始化走 `enqueueWork`；注册不授游戏线程/GL 权 |
| 事件同步调用；网络 Netty 解码 | 主线程显式交接；入队仅保序不保活原连接/实体/安装（[执行权限](../network/overview.md#接收准入与执行权限)） |
| 暂停不断 render；渲染帧与 tick 异步 | 动画归[动画负责方](../animation/overview.md)，不以绘制驱动玩法，暂停不冻结 live 输入 |

动画 worker 独占权不覆盖宿主 live `Entity`/`level`/`Minecraft` 或可选 provider，等 worker 不停集成服。`PlayerPoseSource` 按用途路由（异步世界固定世界源，同步请求先还本实体任务再读安装）：世界正文/共享小人/共享阴影共用真实插值根（展示查询全假）；独立展示（小人/第一人称阴影/背包）用第三人称正面与互斥查询（背包用展示原点去载具偏移）；预览/卡片/捕获/手臂/背景仅走纯动画。

#### 共享事实读写窗口

主线程写窗口维护连接、会话、目录、选择与需求登记，帧首/tick 按[有界调度](../runtime/overview.md#有限工作调度与领域交接)消费入站与后台结果；动画与 GUI worker 仅读冻结输入与私有态。按[帧执行模型](../client-frame.md#哪些访问另有交接)，主线程待全部相关读者退出后统一提交帧归集副作用（网络、`sync`、安装变更）与关页清理（读窗口关页仅置私有标志）。Required bootstrap 在普通帧外 `managedBlock`。

**结果与保证**

第三人称（玩家/载具/投射物）借用内取输出发 hook，返回复核资格后接管并取消默认绘制（切模/销毁/递归求值均拒，禁嵌套绘制）。第一人称完整安装与根姿态成立后发 `SpecialPlayerRenderEvent`，复核同 installation/model/part/output revision 后仅局部消费成功（含空输出）取消 `RenderArmEvent`；背景不取消 `RenderHandEvent`。Consumer 异常原样传播，`finally` 仅归还借用与恢复栈。

**所有权与时序**

绘制事件取消仅影响当次提交，不回滚动画或资源；`PoseStack`/buffer/`GeoRenderData` 限当次借用，禁跨帧/异步留存，不转 batch 提交权或 GPU 关闭权（[渲染提交](../rendering/overview.md#顶点输出与宿主接管)）。

#### 世界特效交接

[世界窗口](../client-frame.md#世界特效窗口)消费两类成功凭据：

1. **世界更新凭据**：主线程收回合格世界更新时独立交付本机镜头与屏幕实例，正文取消/接管/第一人称无正文均不撤（共享阴影无几何权；独立展示/手臂/背景/捕获不产凭据）。
2. **正文几何凭据**：仅原生实际提交（含空输出）按序占位；根变换在栈上同步提取[几何与掩码](../native-runtime/overview.md#特效几何与掩码)与相机相对根/法线逆转置，回调全返且借用仍合格才确认，否则收回且不撤镜头。

远端读 `u_pipelineFlags` 第一人称无正文位，无活跃特效仍记成败（复用[撤销标记](../animation/entity-lifecycle.md#世界特效交接)，不增持模型，仅此记录跳过设备调用）。`EffectsFrameInputs` 几何借至 A 结束。同一正文内按声明复用提取结论，条件与各脉冲分别交付[完整实例](../rendering/effects-pipeline.md#入口选择)。无本机正文掩码恒零，掩码或替换图增持失败拒绝依赖项。两窗口复核原世界、安装、配置与屏蔽态，不重求姿态。A 仅移交 B 计划、设备代与目标持有权，B 至多消费一次，跳过或异常均先关计划再还目标。

### 宿主换代重载与结束

**前置条件与输入**

连接事件必传精确 `Connection`（禁全局替代；[撤销交接](../network/overview.md#连接撤销交接)）。重生、切维与玩家替换更换实体或 `level` 时，即使 UUID/id 不变或连接未断，旧实体资格亦不延续。

**所有权与时序**

停止、卸载与关闭分阶段，收尾不依赖后续 tick/Netty drain，[JVM 退出](../runtime/overview.md#jvm-进程退出)直接放弃运行资源。资源包 reload 独立于 Catalog 扫描（后台 prepare、游戏线程 apply，单 listener 失败不回滚），禁跨 reload 复用句柄，发布与 GPU 操作守各自负责方与 Render thread 约束。

**失败与拒收**

连接建立存储失败的[宿主传播待验证路径](../../status/known-issues/network.md#连接建立失败的宿主传播)须保留失败隔离。

## 设计取舍

- **编译期 checker 与运行期资格分离**：加载前拦截缺依赖、冲突与初始化失败，故障隔离到单类。
- **Builtin 与 API 声明共用生成**：避免双套签名与 helper 语义。

## 实现与验证入口

| 关注点 | 代码入口 |
|---|---|
| 宿主与 capability | `CommonEvent`、`ClientSetupEvent`、`CapabilityEvent` |
| 绘制与可选模组 | `CustomPlayerRenderer`、`SWarfareCompat` |
| handler 兼容回滚 | `ExtensionCompatibilityProcessor`、`ExtensionEventHandlerLoader`、`ExtensionEventHandlerRegistration` |
| 声明与冻结 | `UnifiedDeclarationProcessor`、`DeclarationSchema`、`MolangExtensionLoader` |
| 缺口与诊断 | [动画](../../status/known-issues/animation.md)、[渲染](../../status/known-issues/rendering.md#视觉与接入)、[集成](../../status/known-issues/integration.md)、[诊断](../../verification/resource-diagnostics.md) |
