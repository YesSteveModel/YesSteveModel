# 运行作用域与执行契约

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

运行组合层衔接进程基础设施、客户端服务、游戏服务端与各领域负责方，提供统一的启动、后台执行与关闭边界。运行时按事实寿命划分负责方；即便客户端与内置服务端同处一个 JVM，双方也各自独立维护状态。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 何时取得已发布服务，连接或服务结束后保留什么？ | [服务组装与生命周期](#服务组装与生命周期) |
| 提交有界后台工作后，由谁交付终态并处理拒收？ | [有限工作调度与领域交接](#有限工作调度与领域交接) |

### 共同规则

适用范围：服务组装与生命周期、有限工作调度与领域交接。

运行组合层拉起基础设施与服务，各领域自行裁决接纳、取消、发布与终态；Java OOM 边界见[产品失败边界](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)。

#### 不可变发布

领域边界仅发布完整通过校验的值。Java 侧 QuickBuffers 以嵌套 `Builder` 为唯一可变边界，strict profile 缺必需字段即失败；字节字段写入拷贝、读取独立游标只读视图；JNI 不暴露 message/Builder/allocator。

#### 运行作用域与所有权

| 作用域 | 拥有的事实 | 结束边界 |
|---|---|---|
| 进程常驻（`ProcessResident`） | Native、builtin、存储、Local Catalog、共享执行容量；客户端另持 required default、Ready 缓存、区域 Bake 与启动预热 | JVM 退出或显式关闭服务 |
| 游戏服务端 | 服务端会话、授权、选择、dispatch、内置导出环境 | 本次游戏服务端停止 |
| 客户端 `ClientSessionScope` | 精确连接、业务资格、目录会话和激活、选择与偏好作用域、需求、传输与播放用途 | 原连接撤销或被新连接替换 |
| 实体与 draw | 模型安装、私有求值状态、输出槽与帧内借用 | 实体退休或借用窗口结束 |

退出连接后进程目录与已交付共享资源继续复用（关闭规则见[模型管理](../model-management/overview.md)与[内存边界](../native-runtime/overview.md)）。不归模型 lease 管理的进程辅助保留包括：静态表（`StringPool`、导航/扩展元数据）、可复用静态/`ThreadLocal` 缓冲与线程池、`RuntimeContentStore` 弱引用 wrapper，以及 Netty 池化 `ArrayHeapBuffer`（归还不承诺 RSS 立即回落）。

### 服务组装与生命周期

**前置条件与输入**

客户端服务发布前须通过 required 默认模型验收并移交关闭权；普通目录扫描不阻塞发布。

**结果与保证**

#### 启动与进入世界

下图中箭头表示必需先后顺序，普通目录激活不属于 required 验收：

```mermaid
flowchart TB
    P["进程基础设施与初始 Catalog"] --> D["Dedicated 激活普通目录"]
    P --> C["Client 私有 candidate：固定兼容能力与 locator"]
    C --> F["冻结表达式声明与音频后端"]
    F --> Q["required default 验收"]
    Q --> T["移交服务关闭责任"]
    T --> U["发布唯一客户端服务"]
    U --> A["服务内部激活普通目录"]
    Q -->|失败| X["关闭私有 candidate 并传播原因"]
    T -->|移交失败| X
```

- **宿主接入**：模组构造验 native → Common setup `enqueueWork` 组装 `ModelRuntime`/`ModelSystem`、`ProcessAssetPaths`（一次性探测并发布，全局失败回退实例布局）、存储与初始 Catalog（dedicated 在此激活）→ Client setup `enqueueWork` 验收 required（专用并发与 `managedBlock`）后移交关闭权发布唯一客户端服务 → `ServerAboutToStartEvent`/`ServerStoppingEvent` 启停 `ServerModelService` → `LoggingIn`/`LoggingOut` 按精确 `Connection` 建撤 `ClientSessionScope`。不依赖第三方监听器顺序。
- **Catalog 激活与自动 reload**：Catalog 首次激活时提交后台扫描。客户端进入世界或重连时复用当前目录，集成服也共享该目录。独立服启动时仍自动请求 reload。扫描期间沿用旧快照，新的 reload 请求直接拒绝。

#### 启动模型一次性预热

客户端服务发布后，利用无玩家空档尽力预热一次普通玩家 FULL 资源（每服务生命周期至多一次 Offline `BACKGROUND` 请求，准备几何、MAIN/FP_ARM 输入与 FULL AOT，GUI 按需解析）。

首次 tick 固定 `SessionMode` 与账户 UUID，已有玩家则放弃：`AUTO` 预热 `builtin:default`；显式 `LOCAL` 读本地选择并直接订阅 `ReloadableModelCatalog` 打脏标记，由 tick 按[本地选择恢复规则](../model-management/selection/overview.md#选模准备)汇合。等待期出现玩家、建会话或账户/模式变化即放弃；提交即消耗唯一机会。进入世界交接：等待期放弃；Pending 且同账户同模式 LOCAL 一次性继承 `workOwner`（远端或变化则结束）；Ready 即归还预热 `lease` 转入普通缓存。

**所有权与时序**

#### 结束与替换

客户端按精确 `Connection` 处理断连与替换：新连接前封口旧入站，撤销激活、传输、选择与需求，停播放并释第一人称手臂，迟到旧登出按连接丢弃，未采用独占候选立即关闭；越过开始点的偏好 `restore` 仍可持久化但失采用资格（见[连接撤销交接](../network/overview.md#连接撤销交接)）。游戏服务端在 `ServerStoppingEvent` 逐连接封口释放并关导出环境（见[预览与导出](../asset-pipeline/overview.md#导出批次与提交)），进程基础设施保留复用。

#### JVM 进程退出

**决策**：JVM 进程退出时直接放弃内存态与未提交后台工作（无 shutdown hook，自建线程全 daemon）；已落盘数据由事务、校验与原子发布保护，不承诺在宿主设施销毁前完成 YSM 回收。

#### 进程内受控关闭

断线、退世界、实体退休、换模、淘汰与构造回滚仍按各自生命周期清理。显式 `ModelSystem.close()`（用于候选回滚、测试与受控域终结，不设全局实体屏障）：锁内封口，锁外依次停 **Catalog**（等协调线程与验证池退出、撤候选）→ **客户端 runtime**（关预热、退 `ClientSessionScope`、关音频/预览/资源/投影/远端存储、停执行器、关区域 Bake）→ **服务端 runtime**（停 worker）→ **存储与根**（停派生缓存、`StorageWriteBuffer.closeAndDrain` 排空、关 `DatabaseWork`、释 CACHE 根与 builtin；见[存储关闭](../model-management/storage/preferences.md#周期提交与关闭)）。等待 worker 实际退出，单项失败不跳过并挂入 suppressed，结束恢复中断。

**证据与依赖**

依赖[模型管理契约](../model-management/overview.md#seam-contract)、[网络契约](../network/overview.md#seam-contract)与[支持状态](../../status/support-and-verification.md)。

### 有限工作调度与领域交接

**前置条件与输入**

#### 有限工作与发布

提交前固定输入并建资源保留。各执行域有独立有界容量，有界池 worker 遵循**无反向等待拓扑**：在固定输入上连续执行并交回不可变结果，不阻塞等待网络、宿主回调、owner tick、其他 worker 或 Flight；客户端以扁平任务、可轮询句柄与非阻塞完成队列交接，主线程 tick 按序接纳并按限额排空。

Catalog 协调线程为唯一例外：持独立于验证池的专用容量，可等待 prune 许可与自有验证 worker（不占验证池、不持锁、不等主线程 ACK），验证 worker 不反向等待。

```mermaid
flowchart LR
    Coordinator["Catalog 协调线程：独立容量"] -->|可等待| Prune["Prune 许可"]
    Coordinator -->|可等待| Verify["自有验证 worker"]
    Verify -. "禁止反向等待" .-> Coordinator
    Coordinator -. "禁止等待 ACK" .-> Tick["主线程接纳"]
    Worker["占用有限工作容量的 worker"] -. "禁止等待" .-> External["网络、宿主回调或 owner tick"]
    Worker -. "禁止等待" .-> Dependency["其他 worker 或 Flight"]
```

该拓扑仅约束有界后台域，不限制渲染线程汇合 native 帧计算、启动验收或受控关闭等待。

**结果与保证**

#### 调度与领域终态交接

调度方只负责排队、领取与运行；提交拒收归原负责方清理（网络出站见[传输接管与发送终态](../network/overview.md#传输接管与发送终态)）。接收方在自身窗口复核身份与资格后单写提交再发通知（通知失败不回滚）；拒收不改写原终态也不转嫁清理。

#### 穿戴录制写出

`ClientModelService` 持有一份 `PhysicsRecordings`。主线程串行处理命令、[单目标观察回调](../rendering/overview.md#穿戴物理调试叠加)和 tick。停止接收即撤销本次观察，不等写出。只有受控关闭才取消写出并等待线程退出。断开连接时保留已接纳的前缀供后台收尾。命令只向当前执行者回复，后台不持有命令来源或连接。

每次接纳启动一个 `BELOW_NORMAL` 守护线程，独占输出流和峰值统计。普通记录共享有界 FIFO，另留一个位置用于结束原因与可能的终结故障。主线程按入队成功计数。积压或诊断缺失时在缺口前封口，避免把后继样本拼成连续运动。写端逐条消费脱离安装的值，关闭临时文件成功后才按录制标识发布。打开、写入、关流或发布失败只清理本次创建的临时文件，不覆盖目标。

主线程在命令与 tick 接走结果，即使没有新样本也会解除失败任务的观察。前一线程退出后才能开新录制。最近回执只保留计数、停止原因和文件结果。文件发布成功与采样是否提前结束独立判断，见[视觉物理录制与离线诊断](../../snapshot-release-notes/physics-recording.md)。

#### 跟踪归属与结算

`RuntimeTrace` 按进程启动、客户端与当前逻辑服务端分域维护状态，共享 worker 经 `TraceScope` 沿用工作现场请求端归属（预热沿客户端归属，无请求方的 required 默认模型沿进程启动归属）。客户端跨世界保留开关与手动显隐，登录/跨世界重生/卸载世界清空日志窗和未报摘要并结束旧面板（按实际实体 capability 限临时 ANIMATION）。业务报告调宿主日志，HUD 按显隐接收同正文；窗口切换后在途报告可迟到，摘要由诊断线程在收集锁外报告；停服释放未报窗口。

**所有权与时序**

#### 客户端资源调度

客户端资源拉取分两类优先级：`LOCAL_PLAYER`（真实本地玩家、显式选模 FULL 与 required bootstrap）与 `BACKGROUND`（预热、GUI 假玩家、悬浮预览、其他实体与独立任务），仅作用于加载链路，不入资源身份键。`ClientResourceScheduler` 划出专用 worker 仅消费 `LOCAL_PLAYER` 队列隔离延迟；Flight 与共享准备支持合法本地玩家单向提升未领取任务，不抢占已运行任务；定时器不执行加载解码。

#### 容量与线程策略

Catalog、客户端资源、服务端资源与动画池各有独立有界容量（取 native 物理核数与 JVM 处理器数较小正值，失败回退 JVM 值）；native 渲染池独立限制含调用线程的总并发度。服务端资源 worker 空闲可全退按需重建。

自建后台线程全为 daemon，入口经 `ThreadScheduling.entry` 一次性应用 OS 调度策略（Catalog 协调、后台资源、DB 与临时编译低档；本地玩家、动画与网络 dispatch 正常；见[调用线程调度](../native-runtime/overview.md#调用线程调度)）。**关键前提**：低档线程建的子线程会继承低档态且 `Thread.setPriority(5)` 无法恢复，正常优先级池须在常规线程创建。

**失败与拒收**

成功撤回未领取任务由原负责方收尾；撤回失败不代表完成。已领取任务沿原路径达真实终态，调度日志或线程退出不替代领域结果。

**证据与依赖**

帧计算汇合依赖[渲染契约](../rendering/overview.md#seam-contract)，验证边界见[支持状态](../../status/support-and-verification.md)。

## 设计取舍

- **按事实寿命划作用域 + 无反向等待拓扑**：防断连误关共享资源，从结构消除饱和与关闭死锁环。
- **本地玩家专用 worker**：隔离排队延迟；代价是后台少一个并发位，不消除 I/O/锁/网络/GPU 竞争。
- **一次性启动预热**：前移目标模型加载；代价是提前消耗资源且不保主菜单帧时间上界。
- **JVM 退出放弃优雅关闭**：免退出卡顿并解耦宿主销毁；代价是未提交内存态允许丢失。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `ModelRuntime` / `ModelSystem` | 进程单例发布、受控域组装与有序显式关闭 |
| `ProcessAssetPaths` | 目录一次性探测、全局回退与纯内存发布 |
| `ClientStartup` / `ClientModelService` | Required 验收、关闭权移交、会话作用域与主线程 tick 排空 |
| `StartupModelWarmup` | 首次 tick 目标固定、目录订阅汇合与 `workOwner` 交接 |
| `ServerModelService` | 游戏服务端启停、逐连接封口与内置导出关闭 |
| `ClientResourceScheduler` | `LOCAL_PLAYER`/`BACKGROUND` 队列隔离、单向提升与撤回 |
| `ThreadScheduling` | 自有线程 daemon 工厂与入口 OS 调度策略包装 |
| `RuntimeTrace` / `TraceScope` | 分域跟踪、跨 worker 归属传递与窗口结算 |

设计与验证边界见[支持与证据边界](../../status/support-and-verification.md)。
