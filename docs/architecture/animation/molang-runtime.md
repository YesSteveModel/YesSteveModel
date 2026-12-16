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

用途与主体正交：普通 GUI 卡片/纹理/预览图走独立解释与 `FakePlayer`（取齐定义、设置和共用字符串时先核对[自身 MAIN 声明](../../standards/model-schema/manifest-and-identity.md#main-roaming-声明)及正式程序，不建编译闭包、AOT module 或 arm，不探 FULL 缓存，无持久解释缓存）；世界玩家与中央 FULL 预览走 AOT 与 `AbstractClientPlayer`；intrinsic 仅驻 FULL，player 与 GUI 共用 `LivingEntity` 根约束，载具/投射物动态主体。双路径仅共享底层未绑定动画输入，绑定与寿命完全隔离。

AOT 按选定声明和调用位置检查主体。ROOT 始终取根帧，实参仍在当前帧求值。顶层 CURRENT 在箭头体之外取根，箭头体内取当前派生主体，用户函数的 CURRENT 随调用帧。只有确定取根时才能用根约束提前判定资格。主体许可仍与本轮动作窗口相交。确定拒绝的调用跳过实参，其写入和调用也不进入冻结目录。

因此，纹理页中央完整预览与场景都由宿主提交目标的完整程序清单，引擎据此跨程序推导[脚本布局](molang-static-language.md#隐式脚本结构体)。普通 GUI 只在实际求值时按[动态值规则](molang-interpreter.md#平面结构体与字段写)更新结构体。FULL 编译失败不会切换到 GUI 解释路径。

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

引擎将实际包名和 `EngineCompatibility.SHA256` 计入编译身份。即使开发版本号相同，旧语义制品也无法匹配当前环境独立计算的预期身份，见[缓存与表达式制品](../../abi/maintenance.md#缓存与表达式制品)。暖载从制品还原脚本字段及类型、函数签名、结果、来源告警和短期授权所需的目录，无需重新推导。共享资源不保存实例当前值，新安装的脚本槽仍从缺值开始。

**所有权与时序**

共享准备 pin 将 GUI 与 FULL 各自的 `AnimationStore` 纳入 target 保留；实体只归还执行借用。

玩家自身 FULL MAIN 在同一准备借用内按 `physics/source/<原表下标>` 绑定数值或条件入口。安装初值与逐样本量共用主清单，按量区分阶段，分别保留声明序与目标序。初始化独有的 roaming 名称进入自身 MAIN，借入默认动画后才合成有效布局。手臂独有名称与默认模型的物理程序不参与。编译清单可以排序、合并等价方法，`PhysicsParameterPlan` 始终按[制品来源表](../../standards/model-schema/assets-and-validation.md#视觉物理)调用，每处只取一次值再分发。程序制品命中仍从当前定义建立目标映射，精确容器和目标区分根顺序、合并声明、基值、角限参考和频率上限。执行身份还核对实际借入的默认来源、自身声明、来源版本对应的编译选项、许可和声明环境。显式模型 ID 或相同程序字节均不足以证明这些条件。计划随同一份准备结果及其[原生资产](../native-runtime/overview.md#视觉物理资产与实体世界)保活，不借入默认模型的物理入口。

**失败与拒收**

诊断使用本次装配的模型路径。相同内容可在不同路径下复用，路径不进入制品、缓存键或确定性失败记录。AOT 整单元拒收由加载方按 `YSM_TRACE_RESOURCE` 报告，编译方保留语义位置与原始原因。Janino 的同一生成方法可对应多个程序，关联位置只能用作排查线索。

全局 `YSM_TRACE_ANIMATION` 开启时，AOT 装配和 GUI 首次准备程序会报告语句降级。AOT 缺失符号按单次动画集装配合并。调试面板也写宿主日志，因此只在全局动画跟踪开启时展示选中目标的降级记录。日志输出不参与准备结果的判定。

| 失败阶段 | 结果 |
|---|---|
| 符号缺失、callable 参数数不符、首边界参数类型失配 | 节点局部恢复为 `UNSET`，跳废弃实参，报告留主因 |
| 独立 binding/类型/shape 错误 | 持久入口降级当句为 `UNSET`；临时入口拒绝编译 |
| [反复翻转的写入裁决或同一递归调用点的目标冲突](molang-static-language.md#领域边界与失败) | 持久恢复策略撤回涉事语句并重新定型，安装完整制品。冷建与磁盘还原交付同一来源告警和恢复后的函数目录，短期调用可直接使用目录中的健康签名 |
| 严格策略下的上述错误，或持久恢复无法隔离涉事语句 | 拒绝编译单元，不发布候选 |
| [脚本实参的下标缺少可用选位依据](molang-static-language.md#隐式脚本结构体) | 两种持久策略均在生成前于取参点拒绝单元。宿主报告该目标的内容错误，单元内所有入口均无本次缓存、安装与短期授权 |
| 结构损坏、表示超限、后端异常、取消、artifact/linkage/字典失配 | 拒绝整候选，不发布残缺资源 |

### Invocation 与效果

**边界与权威**

依赖[执行权与任务交接](entity-lifecycle.md#执行权与任务交接)，`EntityExpressionRuntime` 按安装种类分发 AOT 或解释出口。Worker 失败不改生命周期，由主线程接纳后结束精确安装；普通求值禁止重入生命周期入口。

**前置条件与输入**

#### 调用许可与预算

安装与执行权保证 `context`/`binding`/`generation`/`shape`/参数配对。每条顶层表达式重置源帧函数深度，固定许可 = **宿主动作窗口 ∩ entry/layout 上限**：骨骼采样、玩家自身 MAIN 物理数值与条件、controller 动画条件与 config read 上限 `CONTEXT`，其余顶层允许 `ACTION`；用户函数与 provider 沿调用帧继承许可与深度。见[重复观察隔离](../../product-decisions/decisions/animation-isolation.md#ddrender-observation-does-not-repeat-actions)。

同一 `ACTION` 动画指令在窗口关闭时会跳过动作实参，并从调用后继继续。窗口打开时，实参内的控制转移可以提前结束该指令。

**结果与保证**

- 声音/粒子/骨骼即刻提交领域 owner 不回滚；controller 动作仅限 `CodedAnimationController.process` 窗口；Roaming 写入不受门禁限制。
- **初始化顺序**。每次完整安装独占一个 `PlayerEventBuffer`，兼容换纹理沿用。采用 roaming 基线后，首次主推进、带处理器的 `sync` 或配置写入与标签动作中，最先到达的入口先在自己的组件借用内执行一次 `player_init`，随后才运行相应处理器。没有处理器的 `sync` 直接丢弃。配置读取和额外观察都不能提前消耗初始化。
- **本地事件预算**。一次源求值及所有派生轮合计最多接纳 64 个 `ysm.sync`，入队占用，整批结束才归还。超限丢弃新项并计数，也不为它上报。若逐项归还，一个处理器每次只追加一项就能一直运行。
- **交付顺序**。源轮完成组件收尾、保留 roaming 变化并归还 `Evaluation` 后，按 FIFO 为每项开启独立 ACTION 轮。正常返回后才登记该项上报，普通异常或安装失效清空未交付项。帧内等待全部读者归还，帧外等待实体退出调用，两者都在发送前复核原安装与选择。远端仍由[选择队列](../network/player-state.md)逐项交付，初始化不会提前应用下一个状态段。

**所有权与时序**

单实体串行窗口内复用一对 `Evaluation` 与 `MolangContext`，轮末在本地 sync 前释放借用；provider 同步借用严禁重入任何执行入口。`SUBJECT`/`ORIGIN` 归属编译期固定；有效箭头经 `MolangContext.derive` 捕获目标完成样本与玩家投影并复用源帧，不访问目标 runtime/任务，源变量/函数/许可/深度留在源实体，轮末 `finally` 撤借用。

物理计划只借用本轮 `Evaluation`。绑定同时生成每项调用的目标和[原生读入槽](../native-runtime/overview.md#视觉物理资产与实体世界)，初值与采样分别从零编号。空阶段不建计划。数值入口返回 F32，按每个目标的基值做 F32 乘法，乘积须在限幅前有限。条件走布尔入口。角度按作者域限幅后转弧度，链回正强度限幅后乘该声明的频率上限，阻尼转衰减率。转换结果也须有限。

角窗与距离窗在最早可判定时比较。另一端是常量时立即比，否则由第二个到达的端点读取本轮先写的槽，不能读上一轮暂存，也不能假定下限先到。每个声明只调用一次，全部目标通过后才调用下一声明。相同程序对应的另一处声明仍有自己的调用与效果。

在[首次合格主推进](overview.md#时间推进与观察)中，先执行所有初值声明，再执行同轮逐样本声明。初值错误立即终止这两批。首批动态量失败只作废当批，不撤回合法初值。两者都保留已发生的效果，正常结束动画借用。程序执行异常仍按下表处理。解析和求解都在归还借用和复核安装资格后，详见[各类失败的寿命](entity-lifecycle.md#世界玩家视觉物理)。

#### 求值失败

| 失败阶段 | 结果 |
|---|---|
| 主体或 ACTION 门禁拒绝 | 返回声明类型 missing 或 void no-op，不求参、不产诊断 |
| 活跃函数深度超限 | 脚本控制器按 `INSTANCE_EXECUTION` 处理。其他入口截断当前顶层表达式（`0`/`false`/`UNSET`/`void`），重置深度继续下条并交付 sync |
| 普通执行异常 | 包装 `INSTANCE_EXECUTION`（含顶层来源与原异常），清未交付 sync，交 owner 降级 |
| 严重 `Error` 或清理失败 | 原样抛 `Error`；AOT 清理 `ThreadDeath`/非 OOM `VirtualMachineError` 优先，见[失败隔离](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running) |

### 短期执行

**前置条件与输入**

本地 `/ysmclient` command/watch（唯一短期源码入口，网络 sync/config form 只调本地已编译 handler）绑定精确安装、generation、`SubjectBinding` 与冻结布局，不能扩槽或反向重编。

短期表达式只能沿获准持久槽、已有函数版本及其值流取得脚本布局。已有布局允许首次创建值。例如 `v.s` 有数值字段 a，即使实例尚未写过它，`v.s.a=1` 也能创建快照。`t.copy=v.s` 后可独立更新副本的 a。孤立的 `t.copy.a=1` 缺少布局来源，即使目录里有同形布局也拒绝。

冻结目录只保留持久编译后仍可能写入的字段和仍可调用的函数版本。确定跳过的分支及中断调用未进入的后续实参不授予字段或函数版本。取参位置决定整值布局的连接范围，被排除的位置仍可能有自身求值效果。短期编译先按授权选择函数版本，再沿用该版本冻结的正常返回依据来判断 `??`、控制条件及 VALUE 出口。函数内部动作沿本次调用帧判定许可。

| 操作 | 冻结布局限制 |
|---|---|
| 成员读写 | 读布局外的名字得缺值。只可按既有类型写已有字段，类型为 `UNSET` 的字段只能写缺值 |
| 整值赋值、局部中转、条件、`??`、传参和返回 | 各脚本来源的全部规范字段名和类型必须相同，含仅缺值字段。不能用更宽布局补齐，也不能新增函数版本 |
| 整值比较 | 可跨布局[按内容比较](molang-static-language.md#脚本结构体比较)，双方的可写字段不变 |

**结果与保证**

`EXECUTE` 上限 `ACTION`，`WATCH` 上限 `CONTEXT`（均与宿主窗口取交集），共用所在轮 context 与首次失败。宿主在观察轮拒绝进入 `EXECUTE` 会话。

持久顶层按角色消费 F32、BOOLEAN 或 VOID。短期 VALUE 由可达的显式返回与正常尾值共同定型，缺值用 `ExpressionValues.UNSET` 表示，有值结构体交付不可变快照。后续写入不会改变已交付的值，命令显示的类型标识不展开字段。

`/ysmclient molang execute` 在客户端主线程向发起命令的本地玩家交付聊天反馈，玩家实例更换后丢弃在途反馈。短期执行结果保留语法错误分类，由命令选择对应的本地化提示。

**所有权与时序**

`TransientExpressionSession` 三段交付：主线程 **Prepare** 冻结输入与编译保护（提交被拒立还）→ 后台 **Compile** 只读 → 主线程 **Attach** 复核安装与 generation 建 access（过期直关）。`CompileInbox` 原子串行化发布与封口（封前归接收方、封后归编译方，逐项领取）。显式关闭或 `Cleaner` 归还 access、program lease 与配额；换 generation 须重建借用。

**失败与拒收**

访问未知持久槽、违反上述布局限制或出现独立 binding、类型、shape 错误时，拒绝整个编译请求，前面的合法写也不执行。执行前仍须核对本次授权，布局相同的另一代不能接替旧安装。运行时故障沿[求值失败](#求值失败)处理。

## 设计取舍

- **target 共享编译产物、实体隔离实例**：免逐实体代码生成与 classloader，同时防实体间污染。
- **跨纹理复用、main/arm 独立与 GUI 按需解释**：省重复编译与未播分析，代价是 GUI 名称目录驻留与动态分派。
- **GUI 与 FULL 执行绑定隔离**：同模型可并存两绑定、只共享未绑定输入，寿命互不拖累。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `ExpressionHost` / `ExpressionArtifactLookup` | 冻结声明投影、`ExpressionBinding` 与跨仓编译身份 |
| `AnimationStore` / `RenderTargetExpressionModule` | 共享程序/定义/实例封装与后端诊断载体 |
| `EntityExpressionRuntime`、`PlayerEventBuffer` | AOT 与解释分发、轮级上下文复用、安装初始化与本地 sync 交付 |
| `InterpretedExpressionPrograms` | GUI 按需准备、用户函数缓存与角色许可绑定 |
| `MolangContext` | 轮输入借用、许可/深度状态与 `derive` 箭头子环境 |
| `TransientExpressionSession` / `CompileInbox` | 短期源码三段交付、配额与原子关闭权移交 |

验证与缺口：[Molang 声明验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
