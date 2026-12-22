# Molang 运行设计

上级契约：[动画](overview.md#seam-contract)。

## 职责与边界

本页定义产物准备、实体求值轮与效果交接。客户端分普通 GUI 独立解释与 FULL（世界、第一人称手部、中央完整预览）静态检查加 AOT 双路径，共用 `MolangContext`、冻结声明与效果出口，运行态按实体隔离。语言见[共同声明](molang-declarations.md)、[静态语言](molang-static-language.md)与[解释语义](molang-interpreter.md)。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 资源准备方何时交付共享 store，实体绑定还需什么？ | [共享产物准备与准入](#共享产物准备与准入) |
| 实体求值轮如何借用输入、绑定调用并提交效果？ | [Invocation 与效果](#invocation-与效果) |
| command/watch 如何独立编译并交回原 owner？ | [短期执行](#短期执行) |

### 共同规则

适用范围：[共享产物准备与准入](#共享产物准备与准入)、[Invocation 与效果](#invocation-与效果)和[短期执行](#短期执行)。

- **编译与执行分离**：`AnimationStore` 持共享动画与编译/解释资源（[退休](../model-management/client-resources/overview.md#动画资源所有权与退休)）；实体持执行借用并隔离运行态（解释仅共享只追加名称目录）。
- **信任与预算**：外部仅传脚本文本，不传本地身份或摘要（[信任边界](../../product-decisions/decisions/trust-boundaries.md)）。`ExpressionPolicy` 冻结选项、许可与默认 32 层深度上限；编译无人工规模上限，组件异常交 binding owner 降级。

### 共享产物准备与准入

**边界与权威**

`main` 与 `fp_arm` 独立 generation 与布局；冷 AOT 与 GUI 均区分本地与默认来源（除零沿接收模型 `origin_ver`）。声明 Collector 检查依赖与资格后冻结 registry，普通与 builtin-only host 同源派生（intrinsic 无外模组依赖）。`ExpressionArtifactLookup` 与 `ExpressionHost` 将容器、默认投影、配置、冻结声明、`ExpressionBinding`/`BindingPlan`、入口上限、语义摘要、实际包名与 `EngineCompatibility.SHA256` 计入预期身份，变化即重编（[开发期契约](../../product-decisions/requirements/req-preserve-model-semantics.md#bcdevelopment-molang-semantics-use-current-contract)、[缓存与制品](../../abi/maintenance.md#缓存与表达式制品)）。

**前置条件与输入**

#### 执行用途与主体资格

用途与主体正交，双路径仅共享未绑定输入、绑定与寿命隔离，FULL 失败不回退解释：

| 路径 | 主体与准备 | 结构体与缓存 |
|---|---|---|
| 普通 GUI（卡片/纹理/预览图） | `FakePlayer`；独立解释，先核[自身 MAIN 声明](../../standards/model-schema/manifest-and-identity.md#main-roaming-声明)，无 AOT/arm | 按[动态值规则](molang-interpreter.md#平面结构体与字段写)更新，无持久缓存 |
| FULL（世界/手臂/中央预览） | 玩家/中央预览 `AbstractClientPlayer`，载具/投射物动态主体，intrinsic 仅驻 FULL | 全量清单推导[脚本布局](molang-static-language.md#隐式脚本结构体)，走 AOT 准入 |

AOT 主体检查：`ROOT` 恒取根帧（实参留当前帧），`CURRENT` 随顶层/箭头体/函数帧变化；仅确定取根时预判，许可再与动作窗口取交集，确定拒收跳过实参且不入冻结目录。

**结果与保证**

#### 完整准备与准入

```mermaid
flowchart LR
    Input["已验证容器、默认来源与冻结环境"] --> Key["FULL 查找键"]
    Key -->|命中| Load["类加载与 MAIN Roaming 字典核对"]
    Key -->|缺失| Compile["冷编译并解码一次主程序"]
    Compile --> Load
    Load -->|通过| Store["AnimationStore"]
    Store -->|"按 ProgramKey 绑定"| Instance["实体私有实例"]
```

冷/暖加载共走统一准入链，由 `AnimationStore` 交付只读准备对象（同签名许可可共享方法、保独立 `ProgramKey` 与告警）；暖载还原布局、函数与短期授权目录（不含实例值），安装前按真实 subject 建组件与同代 `SubjectBinding`。

**所有权与时序**

共享准备 pin 将 GUI 与 FULL 各自 `AnimationStore` 纳入 target 保留，实体仅归还执行借用。玩家自身 FULL MAIN 在同借用内绑定物理初值与逐样本入口（不借默认物理与手臂独有名），`PhysicsParameterPlan` 按[制品来源表](../../standards/model-schema/assets-and-validation.md#视觉物理)每处求一次再分发，命中仍重建映射并核对环境与声明，随[原生资产](../native-runtime/overview.md#视觉物理资产与实体世界)保活。

**失败与拒收**

诊断路径不入制品、缓存键或失败记录；`YSM_TRACE_RESOURCE`/`YSM_TRACE_ANIMATION` 不影响判定。

| 失败阶段 | 结果 |
|---|---|
| 符号缺失、callable 参错、首边界失配 | 局部恢复 `UNSET`，跳废弃实参留主因 |
| 独立 binding/类型/shape 错 | 持久降级当句 `UNSET`；临时拒编译 |
| [反复翻转或递归冲突](molang-static-language.md#领域边界与失败) | 持久恢复撤句重定型（冷/暖载一致）；严格或不可隔离拒单元 |
| [脚本实参下标缺选位依据](molang-static-language.md#隐式脚本结构体) | 两种持久策略于取参点拒整单元（无缓存、安装与短期授权） |
| 损坏、超限、后端异常、取消或失配 | 拒整候选，不发布残缺资源 |

### Invocation 与效果

**边界与权威**

依赖[执行权与任务交接](entity-lifecycle.md#执行权与任务交接)，`EntityExpressionRuntime` 按安装分发 AOT 或解释；worker 失败由主线程降级精确安装，普通求值禁重入生命周期。

**前置条件与输入**

#### 调用许可与预算

- **许可交集**：固定许可取**宿主动作窗口 ∩ entry/layout 上限**（骨骼、物理、特效条件/参数、controller 动画条件与 config read 上限 `CONTEXT`，余顶层 `ACTION`）；函数与 provider 继承许可与深度；`ACTION` 关时跳过动作实参（[重复观察隔离](../../product-decisions/decisions/animation-isolation.md#ddrender-observation-does-not-repeat-actions)）。
- **特效与脉冲**：特效仅绑自身 MAIN 零参入口，仅 `startup`/`dynamic` 借当前实例（非有限数退默认值）；采样定持续镜头与 COW 骨覆盖，轮后 `sync` 留待下轮。[两脉冲入口](molang-declarations.md#世界特效内建)于[采样点](overview.md#世界特效采样)读启动变量，上限 600s、32 待处理/16 活跃（超限丢新；条件与持续不占配额）。

**结果与保证**

声音/粒子/骨骼即刻提交不回滚；controller 动作限 `CodedAnimationController.process` 窗口；Roaming 写不受门禁限制。单安装独占 `PlayerEventBuffer`（兼容换纹理沿用）：首个主推进、有处理器 `sync`、配置写或标签动作先执行一次 `player_init`（无处理器 `sync` 弃，配置读与观察不消耗）。单源求值及派生轮总预算 64 个 `ysm.sync`（整批结束归还防循环，超限弃不上报）；源轮还 `Evaluation` 后按 FIFO 逐项开独立 ACTION 轮，正常返回才登记上报（发前复核安装与选择），异常或安装失效清未交付项；远端经[选择队列](../network/player-state.md)逐项交付。

**所有权与时序**

单实体串行窗口复用 `Evaluation`+`MolangContext`（本地 sync 前释借用，provider 禁重入）；箭头经 `MolangContext.derive` 借目标完成样本与玩家投影（不取执行权，状态留源实体，`finally` 撤借用）。物理计划借本轮 `Evaluation` 按序各求一次写[原生读入槽](../native-runtime/overview.md#视觉物理资产与实体世界)（结果须有限，角/距窗二端到即比），[首次合格主推进](overview.md#时间推进与观察)先初值批后逐样本批（初值错止两批，逐样本错保初值），解析求解延至还借用与复核资格后（[失败寿命](entity-lifecycle.md#世界玩家视觉物理)）。

#### 求值失败

| 失败阶段 | 结果 |
|---|---|
| 主体或 ACTION 门禁拒 | 返声明类型 missing 或 void no-op，不求参、无诊断 |
| 活跃函数深度超限 | 脚本控制器按 `INSTANCE_EXECUTION`；余入口截断当前顶层，重置深度继续并交付 sync |
| 普通执行异常 | 包 `INSTANCE_EXECUTION`（含顶层来源），清未交付 sync，交 owner 降级 |
| 严重 `Error` 或清理失败 | 原样抛 `Error`；AOT 清理 `ThreadDeath`/非 OOM `VirtualMachineError` 优先（[失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)） |

### 短期执行

**前置条件与输入**

`/ysmclient` command/watch（唯一短期源码入口；网络 sync/config 仅调已编译 handler）绑定精确安装、generation、`SubjectBinding` 与冻结目录，禁扩槽或重编。脚本布局仅沿获准持久槽、冻结可达函数版本及其值流获取（孤立局部禁创布局；跳过路径不授字段或版本）。

| 操作 | 冻结布局限制 |
|---|---|
| 成员读写 | 读布局外得缺值；仅按既有类型写已有字段（`UNSET` 仅写缺值） |
| 整值流（赋值/条件/`??`/参/返） | 各来源规范字段名与类型全一致，禁补宽或新增版本 |
| 整值比较 | 跨布局[按内容比较](molang-static-language.md#脚本结构体比较)，不改可写字段 |

**结果与保证**

`EXECUTE` 上限 `ACTION`（观察轮拒入），`WATCH` 上限 `CONTEXT`（与宿主窗口取交集）。短期 VALUE 由可达返回与尾值定型（缺值 `ExpressionValues.UNSET`，结构体返不可变快照）；命令反馈于主线程发往原本地玩家，换例即弃。

**所有权与时序**

`TransientExpressionSession` 三段交付：主线程 **Prepare** 冻结与配额（拒立还）→ 后台只读 **Compile** → 主线程 **Attach** 复核安装与 generation 建 access（过期直关）。`CompileInbox` 原子串行化发布与封口（封前归接收方、封后归编译方）；显式关闭或 `Cleaner` 回收资源，换 generation 重建。

**失败与拒收**

未知持久槽、违背布局或静态错拒整请求（不执行前置写）。执行前重核授权（同布局异代禁接替）；运行故障沿[求值失败](#求值失败)。

## 设计取舍

- **target 共享产物、实体隔离实例**：免逐实体代码生成与 classloader，防实体污染。
- **跨纹理复用、main/arm 独立与 GUI 按需解释**：省重复编译与未播分析，代价是 GUI 名称目录驻留与动态分派。
- **GUI 与 FULL 绑定隔离**：同模型可并存两绑定、仅共享未绑定输入，寿命互不拖累。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `ExpressionHost` / `ExpressionArtifactLookup` | 冻结声明投影、`ExpressionBinding` 与跨仓编译身份 |
| `AnimationStore` / `RenderTargetExpressionModule` | 共享程序/定义/实例封装与后端诊断载体 |
| `EntityExpressionRuntime` / `PlayerEventBuffer` | AOT/解释分发、上下文复用、安装初始化与本地 sync 排空 |
| `InterpretedExpressionPrograms` | GUI 按需准备、用户函数缓存与角色许可绑定 |
| `MolangContext` | 轮输入借用、许可/深度状态与 `derive` 箭头子环境 |
| `TransientExpressionSession` / `CompileInbox` | 短期源码三段交付、配额与原子关闭权移交 |

验证：[Molang 声明验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
