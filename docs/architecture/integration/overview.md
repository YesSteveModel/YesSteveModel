# 游戏与扩展接入

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

接入层衔接宿主（Minecraft 1.20.1 / Forge 47.4）与 YSM 领域模块，转交实体、事件、组件与绘制上下文，并承担扩展声明装载与发布；适配其他版本、加载器或可选模组须重核宿主前提。

## Seam Contract

- 扩展接纳与声明冻结：[扩展发布](#扩展接纳与声明发布)。
- 宿主输入与 draw 借用：[输入与绘制](#宿主输入与绘制借用)。
- 连接、实体、reload 与停止事实：[换代与结束](#宿主换代重载与结束)。

### 共同规则

适用范围：本页三项交接。

接入层不常驻统领模型/动画/网络的全局实例：setup 建绑定，`entity capability` 关联实体与负责方，draw hook 仅借用当次上下文；扩展全局声明资格与实体 installation 组件实例独立。联动范围见[模组联动](../../product-decisions/requirements/req-integrate-mod-content.md)、[联动风险](../../product-decisions/decisions/integration-risk.md)，现状见[动画问题](../../status/known-issues/animation.md)。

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

普通模型、接入或可选模组错误按[普通失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)降级，[Required default](../../product-decisions/shared.md#condefault-failure-exception) 与 [fallback `VertexConsumer`](../../product-decisions/decisions/failure-isolation.md#bcrender-failure-does-not-corrupt-scene) 例外不外扩。资源诊断仅被动观察，见[诊断实现](../../verification/resource-diagnostics.md)。

### 扩展接纳与声明发布

**前置条件与输入**

扩展装载拆分“资格判定”与“类加载”，读来源文件 mod 集、扫描类名与同源元数据（归属确认前诊断仅标文件与类名）：

- **来源归属**：显式 `modId` 须属来源文件 mod 集；省略须恰有一有效 mod，他文件同名 mod 不背书；注解处理器原样保存显式值，不推测归属。
- **双路径资格**：auto 走 CLIENT checker，manual 验同 resource URL 唯一前检票据；未交/重复/双路/迟到均拒，不直收 `Class`。
- **一次性冲突**：成员覆盖后在全合格候选一次计算：同验证 mod id 公共 namespace 可合并，异 mod 共享拒全冲突类；跨类同 symbol 拒全涉及类（含 builtin）；无真实导出默认 namespace 不占额；连锁冲突全端点拒收，不重选赢家。

**结果与保证**

冻结按“来源与全量依赖（all-of）→ 资格入口（checker/ticket）→ 全候选冲突判定并全量拒收 → 类解析/绑定/初始化 → 一次冻结不可变 registry”推进（被拒类无占位/fallback）。同次接纳同时派生普通与 intrinsic 声明视图（过滤见[默认模型边界](../model-management/client-resources/default-model.md#边界与权威)，builtin 身份由可信来源判定）。

**所有权与时序**

编译期 checker 仅把关声明格式与基本依赖，方法、helper、可见性与 linkage 在绑定阶段核验（[作者声明契约](../animation/molang-declarations.md)）。组件实例按“声明类 + 实体安装”定位，局部故障不撤全局资格。`SubjectBinding` 冷准备核验作用域、`SUBJECT` 静态约束与精确 `Entity`/`List` 返回类型，`ORIGIN` 留原 receiver。

**失败与拒收**

#### 失败隔离与声明寿命

可选事件 handler 在 `FMLLoadCompleteEvent` 收集，`ExtensionEventHandlerRegistration.prepare()` 先于构造做版本兼容检查（warning 不阻断）：构造失败结束接入；注册失败在原总线对同实例 `unregister` 回滚（回滚失败附加异常并标可能残留监听）。可选模组适配（如 `SWarfareCompat` 限 `0.8.7.1`）的 checker/linkage 异常捕获与 YSM 绘制/consumer 异常传播严格分离。见[注册回滚验证](../../status/known-issues/integration.md#可选-handler-注册回滚)。

**证据与依赖**

声明存在不代表宿主已接通或稳定 API；未接通入口见[渲染问题](../../status/known-issues/rendering.md#扩展接线)。

### 宿主输入与绘制借用

**前置条件与输入**

| 宿主事实 | YSM 接入边界 |
|---|---|
| 客户端 game/tick/render 共 Render thread；集成服独立 Server thread | 按实际负责方窗口访问；不用 `Dist.CLIENT` 推逻辑客户端 |
| `FMLCommonSetupEvent` / `FMLClientSetupEvent` 并行派发 | 游戏线程初始化走 `enqueueWork`；客户端注册不授游戏线程或 GL 权限 |
| 运行期事件同步调用；Forge 网络默认 Netty 解码 | 主线程显式交接；入队仅保序，不保活原连接/实体/安装（[执行权限](../network/overview.md#接收准入与执行权限)） |
| 暂停不断 render；渲染帧与逻辑 tick 非一一对应 | 动画推进归[动画负责方](../animation/overview.md)，不以绘制驱动玩法，不视暂停为 live 输入冻结 |

动画 worker 独占权不覆盖宿主 live `Entity`/`level`/`Minecraft` 或可选 provider；等 worker 不停集成服，并发缺口见[线程与生命周期状态](../../status/known-issues/animation.md#context线程与生命周期)。

安装接纳后，`PlayerPoseSource` 按真实主体、用途、相机和[清单策略](../../standards/model-schema/manifest-and-identity.md)选择求值上下文。异步世界派发固定使用世界来源。同步请求先归还本实体任务，再读实际安装的选项，无物理资产时路由相同。实际 pass 只负责许可和绘制。

| 请求 | 姿态与查询 | 物理根 |
|---|---|---|
| 世界正文、共享小人、共享阴影，任一路先到 | 世界。本地按相机，其他玩家第三人称正面 | 真实插值根和乘客变换 |
| 开启独立更新的 HUD 或配置页小人 | 第三人称正面，`ysm.rendering_in_paperdoll` 为真 | 同世界，排除屏幕偏航与缩放 |
| 开启独立更新的第一人称本地 Iris 阴影，含单独发起的 pass | 第三人称正面，`ysm.rendering_in_shadow` 为真 | 同世界 |
| 背包实际玩家 | 第三人称正面，`ysm.rendering_in_inventory` 为真 | 展示原点和临时身体偏航，不叠加载具位移或替换朝向 |

三个展示查询在世界求值时都为假，独立展示各自只命中对应项。`ysm.person_view` 按第一人称、第三人称背面、第三人称正面依次为 0、1、2，`query.is_first_person` 等价于视角为 0。请求插值用于读取姿态，世界游戏 tick 加事件实际插值用作物理时钟。背包请求 1 时实际插值来自 `Minecraft.getFrameTime()`。预览、卡片、捕获、手臂、背景和 FirstPersonMod 身体保持纯动画。

#### 共享事实读写窗口

连接、会话、目录、选择与需求登记由主线程写窗口维护，帧首/tick 按[有界调度](../runtime/overview.md#有限工作调度与领域交接)消费入站与后台结果。动画与 GUI worker 消费冻结输入与私有态。按[客户端帧执行模型](../client-frame.md#哪些访问另有交接)，主线程在全部相关读者退出后提交帧归集器副作用（网络、`sync` 和安装变更）及关页清理。读窗口内关页只设置页面私有标志。见[任务交接](../animation/entity-lifecycle.md#执行权与任务交接)、[关页边界](../model-management/demand/overview.md#需求取消与失败归属)。主线程独占字段单一视图读；外部回调/队列/DB/Cleaner 各自同步；Required bootstrap 在普通帧外用 `managedBlock`。

**结果与保证**

模组总线暴露 `api.model.v0`、`api.rendering.v0` 与 `RegisterModelLocatorEvent`。第三人称 `ReplacePlayerRenderEvent`（及投射物/载具 mixin）同次借用内取有效结果并发布 hook，返回复核资格后接管并取消默认绘制；装配期间切模/reset/销毁/递归求值均拒，不支持嵌套绘制。第一人称在门禁、完整安装与精确根姿态成立后发 `SpecialPlayerRenderEvent`，返回复核同 installation/model/part/output revision（任变拒收不重算），仅局部消费成功（含合法空输出/隐藏）后取消对应 `RenderArmEvent`，背景不取消 `RenderHandEvent`。Consumer 异常原样传播，`finally` 仅归还借用与恢复栈。

**所有权与时序**

`RenderModelEvent`/`RenderLayerEvent` 取消仅影响当次提交，不回滚动画或资源；`PoseStack`/buffer/`GeoRenderData` 仅当次 draw 借用，禁跨帧/异步保存，不转 batch 提交权或 GPU 关闭权。见[渲染提交](../rendering/overview.md#顶点输出与宿主接管)、[客户端资源](../model-management/client-resources/overview.md#引用撤销与物理关闭)。

**证据与依赖**

依赖[渲染提交](../rendering/overview.md#顶点输出与宿主接管)与[实体执行权](../animation/entity-lifecycle.md#执行权与任务交接)；限制见[线程与生命周期状态](../../status/known-issues/animation.md#context线程与生命周期)。

### 宿主换代重载与结束

**前置条件与输入**

连接事件须传精确 `Connection` 给[连接负责方](../network/overview.md#连接撤销交接)，禁以全局连接替代。重生、切维与客户端玩家替换更换底层实体或 `level`，UUID/entity id 不变或连接未断时旧实体资格不延续（[对象寿命](../animation/entity-lifecycle.md#对象寿命与模型使用)）。

**所有权与时序**

停止请求、世界卸载与底层关闭分属不同阶段（`ServerStoppingEvent` 不覆盖异常退出，客户端关请不代表 Render/集成服/GPU 已停）；接入层仅转交事实，收尾不依赖后续 tick/Netty drain，[JVM 退出](../runtime/overview.md#jvm-进程退出)直接放弃运行资源（[结束与替换](../runtime/overview.md#结束与替换)）。资源包重载独立于本地 Catalog 扫描（两阶段 listener 后台 prepare、游戏线程 apply；宿主先关替换内部 manager 再回调，单 listener 失败不回滚），禁跨 reload 复用旧流/pack 句柄，发布与 GPU 操作各满足负责方与 Render thread 要求（[目录交接](../model-management/catalog/overview.md#seam-contract)、[Ready 交接](../model-management/client-resources/overview.md#ready-与宿主交接)）。

**失败与拒收**

连接建立普通存储失败存在[宿主传播待验证路径](../../status/known-issues/network.md#连接建立失败的宿主传播)，该入口须保留失败隔离。

**证据与依赖**

重载观察项、capability 替换与可选模组缺口见[渲染状态](../../status/known-issues/rendering.md#重复消费与第一人称)。

## 设计取舍

- **编译期 checker 与运行期资格分离**：解耦兼容检查与类加载，加载前拦截缺依赖、冲突与初始化失败，故障隔离到单类。
- **Builtin 与 API 声明共用生成**：复用声明模式与 helper 生成，避免双套签名语义。

## 实现与验证入口

| 关注点 | 代码入口 |
|---|---|
| 宿主与 capability | `CommonEvent`、`ClientSetupEvent`、`CapabilityEvent` |
| 绘制与可选模组 | `CustomPlayerRenderer`、`SWarfareCompat` |
| handler 兼容回滚 | `ExtensionCompatibilityProcessor`、`ExtensionEventHandlerLoader`、`ExtensionEventHandlerRegistration` |
| 声明与冻结 | `UnifiedDeclarationProcessor`、`DeclarationSchema`、`MolangExtensionLoader` |
| 缺口与诊断 | [渲染状态](../../status/known-issues/rendering.md#视觉与接入)、[集成状态](../../status/known-issues/integration.md)、[资源诊断](../../verification/resource-diagnostics.md) |
