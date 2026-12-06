# Molang 运行设计

上级契约：[动画](overview.md#seam-contract)。

## 职责与边界

本页细化产物准备、实体表达式求值与效果交接。客户端分两条执行路径：普通 GUI 按需独立解释；FULL（世界、第一人称手部、中央完整预览）全量静态检查并 AOT 编译。两条路径共用 `MolangContext`、冻结声明与效果出口，实例状态按实体隔离。语言与声明见[共同声明](molang-declarations.md)、[静态语言](molang-static-language.md)与[解释语义](molang-interpreter.md)。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 资源准备方何时能交付共享 store，实体绑定还需什么？ | [共享产物准备与准入](#共享产物准备与准入) |
| 实体求值轮如何借用输入、绑定调用并提交效果？ | [Invocation 与效果](#invocation-与效果) |
| command、watch 或网络执行如何独立编译并交回原 owner？ | [短期执行](#短期执行) |

### 共同规则

适用范围：[共享产物准备与准入](#共享产物准备与准入)、[Invocation 与效果](#invocation-与效果)和[短期执行](#短期执行)。

- **编译与执行分离**：`AnimationStore` 持共享动画数据与 AOT/解释资源；实体持执行借用并隔离组件、实例、Roaming 与 controller（解释环境只共享只追加名称目录）。退休见[客户端资源](../model-management/client-resources/overview.md#动画资源所有权与退休)。
- **信任与预算**：模型与远端仅提供脚本文本，不传本地 `ProgramId`/`SubjectBinding`/摘要（[信任边界](../../product-decisions/decisions/trust-boundaries.md)）。`ExpressionPolicy` 冻结语言选项、许可与默认 32 层活跃用户函数深度上限（`LOOP` 截断上限，`FOR_EACH` 不截断）；编译链无人工规模上限（生成器自动拆分），完整校验编码、类型、JVM 表示与取消。Component 异常交实体绑定 owner 降级。

### 共享产物准备与准入

**边界与权威**

`main` 与 `fp_arm` 独立 generation 与变量布局（body 分发 `player_init`/`player_update`/`sync`/`config`）；冷 AOT 与 GUI 均区分本地与默认补全来源命名空间（除零选项取接收模型 `origin_ver`）。

**跨仓编译身份与冻结声明投影**：声明 Collector 完成来源/冲突/all-of 依赖/类级资格检查后冻结 registry，普通 host 与 builtin-only host 从同一次冻结派生（intrinsic 仅挑可信无外模组依赖声明）。`ExpressionArtifactLookup` 将容器/默认投影/目标/集合/配置/冻结声明/事件/链接交给引擎期望身份，引擎补入编译选项、后端与运行时 ABI；`ExpressionHost` 冻结 `ExpressionBinding` 并将声明环境、`BindingPlan`、入口上限与语义实现摘要计入身份（实现变化即重编，见[开发期契约](../../product-decisions/requirements/req-preserve-model-semantics.md#bcdevelopment-molang-semantics-use-current-contract)）。

**前置条件与输入**

#### 执行用途与主体资格

用途与主体正交：普通 GUI 卡片/纹理/预览图走独立解释与 `FakePlayer`（不建完整 inventory/编译闭包/AOT module/arm，不探 FULL 缓存，无持久解释缓存）；世界玩家与中央 FULL 预览走 AOT 与 `AbstractClientPlayer`；intrinsic 仅驻 FULL，player 与 GUI 共用 `LivingEntity` 根约束，载具/投射物动态主体。AOT 可静态简化根主体，箭头子主体仍动态检查。双路径仅共享底层未绑定动画输入，绑定与寿命完全隔离。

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

冷编译、内存缓存与磁盘加载共走同一准入链：验证、加载、链接并核对有效 `MAIN` Roaming 字典后由 `AnimationStore` 交付只读准备对象（每来源绑定不可变 `ProgramRef`）。同编译内签名与许可相同的来源可共享执行方法，但仍各持 `ProgramKey`、`SemanticLocation` 与独立告警（借入双角色函数将 `@` 编为 `%40`）。实体安装前按真实 subject 建组件与同代 `SubjectBinding`。

**所有权与时序**

共享准备 pin 将 GUI 与 FULL 各自的 `AnimationStore` 纳入 target 保留；实体只归还执行借用。

**失败与拒收**

| 失败阶段 | 结果 |
|---|---|
| 符号缺失、callable 参数数不符、首边界参数类型失配 | 节点局部恢复为 `UNSET`，跳废弃实参，报告留主因 |
| 独立 binding/类型/shape 错误 | 持久入口降级当句为 `UNSET`；临时入口拒绝编译 |
| 结构损坏、表示超限、后端异常、取消、artifact/linkage/字典失配 | 拒绝整候选，不发布残缺资源 |

### Invocation 与效果

**边界与权威**

依赖[执行权与任务交接](entity-lifecycle.md#执行权与任务交接)，`EntityExpressionRuntime` 按安装种类分发 AOT 或解释出口。Worker 失败不改生命周期，由主线程接纳后结束精确安装；普通求值禁止重入生命周期入口。

**前置条件与输入**

#### 调用许可与预算

安装与执行权保证 `context`/`binding`/`generation`/`shape`/参数配对。每条顶层表达式重置源帧函数深度，固定许可 = **宿主动作窗口 ∩ entry/layout 上限**：骨骼采样、controller 动画条件与 config read 上限 `CONTEXT`，其余顶层允许 `ACTION`；用户函数与 provider 沿调用帧继承许可与深度。见[重复观察隔离](../../product-decisions/decisions/animation-isolation.md#ddrender-observation-does-not-repeat-actions)。

**结果与保证**

- 声音/粒子/骨骼即刻提交领域 owner 不回滚；controller 动作仅限 `CodedAnimationController.process` 窗口；Roaming 写入不受门禁限制。
- **本地 `ysm.sync` FIFO 排空重入规则**：登记拷贝参数/来源/安装身份并尝试上报；源轮完成组件收尾、保留 roaming 投影、关 `MolangContext` 并归还 `Evaluation` 后，runtime 以 FIFO 排空，processor 为每项开新 ACTION 轮并复用 `Evaluation`（排空期新 sync 同迭代消费）。深度终止保留载荷；普通异常/安装拒收/严重退出清空余项。

**所有权与时序**

单实体串行窗口内复用一对 `Evaluation` 与 `MolangContext`，轮末在本地 sync 前释放借用；provider 同步借用严禁重入任何执行入口。`SUBJECT`/`ORIGIN` 归属编译期固定；有效箭头经 `MolangContext.derive` 捕获目标完成样本与玩家投影并复用源帧，不访问目标 runtime/任务，源变量/函数/许可/深度留在源实体，轮末 `finally` 撤借用。

#### 求值失败

| 失败阶段 | 结果 |
|---|---|
| 主体或 ACTION 门禁拒绝 | 返回声明类型 missing 或 void no-op，不求参、不产诊断 |
| 活跃函数深度超限 | 截断当前顶层表达式（`0`/`false`/`UNSET`/`void`），重置深度继续下条并交付 sync |
| 普通执行异常 | 包装 `INSTANCE_EXECUTION`（含顶层来源与原异常），清未交付 sync，交 owner 降级 |
| 严重 `Error` 或清理失败 | 原样抛 `Error`；AOT 清理 `ThreadDeath`/非 OOM `VirtualMachineError` 优先，见[失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running) |

### 短期执行

**前置条件与输入**

本地 `/ysmclient` command/watch（唯一短期源码入口，网络 sync/config form 只调本地已编译 handler）绑定精确安装、generation、`SubjectBinding` 与冻结布局，不能扩槽或反向重编。

**结果与保证**

`EXECUTE` 上限 `ACTION`，`WATCH` 上限 `CONTEXT`（均与宿主窗口取交集），共用所在轮 context 与首次失败。

`/ysmclient molang execute` 在客户端主线程向发起命令的本地玩家交付聊天反馈，玩家实例更换后丢弃在途反馈。短期执行结果保留语法错误分类，由命令选择对应的本地化提示。

**所有权与时序**

`TransientExpressionSession` 三段交付：主线程 **Prepare** 冻结输入与编译保护（提交被拒立还）→ 后台 **Compile** 只读 → 主线程 **Attach** 复核安装与 generation 建 access（过期直关）。`CompileInbox` 原子串行化发布与封口（封前归接收方、封后归编译方，逐项领取）。显式关闭或 `Cleaner` 归还 access、program lease 与配额；换 generation 须重建借用。

**失败与拒收**

独立 binding/类型/shape 错直接拒编；运行时故障沿[求值失败](#求值失败)处理。

## 设计取舍

- **target 共享编译产物、实体隔离实例**：免逐实体代码生成与 classloader，同时防实体间污染。
- **跨纹理复用、main/arm 独立与 GUI 按需解释**：省重复编译与未播分析，代价是 GUI 名称目录驻留与动态分派。
- **GUI 与 FULL 执行绑定隔离**：同模型可并存两绑定、只共享未绑定输入，寿命互不拖累。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `ExpressionHost` / `ExpressionArtifactLookup` | 冻结声明投影、`ExpressionBinding` 与跨仓编译身份 |
| `AnimationStore` / `RenderTargetExpressionModule` | 共享程序/定义/实例封装与后端诊断载体 |
| `EntityExpressionRuntime` | AOT/解释分发、轮级上下文复用与 sync FIFO 排空 |
| `InterpretedExpressionPrograms` | GUI 按需准备、用户函数缓存与角色许可绑定 |
| `MolangContext` | 轮输入借用、许可/深度状态与 `derive` 箭头子环境 |
| `TransientExpressionSession` / `CompileInbox` | 短期源码三段交付、配额与原子关闭权移交 |

验证与缺口：[Molang 声明验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
