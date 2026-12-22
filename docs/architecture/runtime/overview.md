# 运行作用域与执行契约

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

运行组合层衔接进程基础设施、客户端、服务端与各领域负责方，统一启动、后台执行与关闭边界；按事实寿命划责，客户端与内置服务端同 JVM 仍独立。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 何时取已发布服务，结束后留什么？ | [服务组装与生命周期](#服务组装与生命周期) |
| 提交有界后台工作，谁交付终态与拒收？ | [有限工作调度与领域交接](#有限工作调度与领域交接) |

### 共同规则

适用范围：服务组装与生命周期、有限工作调度与领域交接。

运行组合层拉起基础设施与服务，各领域自决接纳、取消、发布与终态；OOM 见[失败边界](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)。

#### 不可变发布

领域边界仅发过检值。Java QuickBuffers 以嵌套 `Builder` 为唯一可变边界，strict profile 缺必需字段即败；字节写拷贝、读独立游标视图；JNI 不露 message/Builder/allocator。

#### 运行作用域与所有权

| 作用域 | 拥有事实 | 结束边界 |
|---|---|---|
| 进程常驻（`ProcessResident`） | Native、builtin、存储、Catalog、共享容量；客户端另持 required、Ready 缓存、区域 Bake、预热 | JVM 退出或显式关服务 |
| 游戏服务端 | 会话、授权、选择、dispatch、导出环境 | 服务端停止 |
| 客户端 `ClientSessionScope` | 精确连接、业务资格、目录会话、选择偏好、需求、传输、播放 | 连接撤销或替换 |
| 实体与 draw | 模型安装、私有求值态、输出槽、帧内借用 | 实体退休或借用结束 |

退连后进程目录与共享资源复用（见[模型管理](../model-management/overview.md)、[内存边界](../native-runtime/overview.md)）。非 lease 辅助保留含静态表、静态/`ThreadLocal` 缓冲与池、`RuntimeContentStore` 弱引用及 Netty 池化缓冲（不保 RSS 回落）。

### 服务组装与生命周期

**前置条件与输入**

客户端发布前须通过 required 验收并移交关权；普通目录扫描不阻发布。

**结果与保证**

#### 启动与进入世界

箭头为必需先后序，普通目录激活不属 required：

```mermaid
flowchart TB
    P["进程基础设施与初始 Catalog"] --> D["Dedicated 激活普通目录"]
    P --> C["Client 私有 candidate：固定兼容能力与 locator"]
    C --> F["冻结表达式声明与音频后端"]
    F --> Device["私有服务接入特效设备与宿主任务队列"]
    Device --> Q["required default 验收"]
    Q --> T["移交服务关闭责任"]
    T --> U["发布唯一客户端服务"]
    U --> A["服务内部激活普通目录"]
    Q -->|失败| X["关闭私有 candidate 并传播原因"]
    T -->|移交失败| X
```

- **宿主接入**：构造验 native → Common setup 装 `ModelRuntime`/`ModelSystem`、`ProcessAssetPaths`（失败回退实例布局）、存储与 Catalog（dedicated 激活）→ Client setup 验 required（专用并发与 `managedBlock`）并发布唯一客户端服务 → `ServerAboutToStartEvent`/`ServerStoppingEvent` 启停 `ServerModelService` → `LoggingIn`/`LoggingOut` 按 `Connection` 建撤 `ClientSessionScope`。
- **设备与 Catalog**：required 前渲染线程必读 `GL_MAX_TEXTURE_SIZE`，新 LWJGL 上下文后下轮 `runTick` 换纹理代重取（无效沿[固定规格](../../standards/model-schema/assets-and-validation.md#模型纹理尺寸)），仅限额变通知[客户端目录与资源](../model-management/client-resources/overview.md#申请与观察)不重扫。Catalog 首激活后台扫描；客户端复用目录（集成服共享），独立服启动自动 reload，扫描期沿旧快照拒新 reload。

#### 启动模型一次性预热

发布后趁无玩家尽力预热一次玩家 FULL。离线加载走 `BACKGROUND`，特效准备使用普通外帧额度，菜单帧也能推进。首 tick 定 `SessionMode` 与 UUID：`AUTO` 预热 `builtin:default`，显式 `LOCAL` 读本地选择并订 `ReloadableModelCatalog` 按[选模恢复](../model-management/selection/overview.md#选模准备)汇合。遇玩家/建会话/账户或模式变即弃，超限仅目录或限额变后复核。进世界：等期弃；Pending 同账户同模式 LOCAL 一次继承 `workOwner`；Ready 还 lease 入缓存。

**所有权与时序**

#### 结束与替换

客户端按 `Connection` 断连替换：封旧入站，撤激活/传输/选择/需求，停播释 FP 手臂，丢迟到旧登出，关未采独占候选；越过开始点的偏好 `restore` 可持久化但失采用资格（见[连接撤销交接](../network/overview.md#连接撤销交接)）。服务端停服逐连封口并关导出（见[导出批次与提交](../asset-pipeline/overview.md#导出批次与提交)），进程设施复用。

#### JVM 进程退出

**决策**：JVM 退出放弃内存态与未提交工作（无 shutdown hook，全 daemon）；落盘数据由事务、校验与原子发布保护。

#### 进程内受控关闭

`ModelSystem.close()`（无全局实体屏障）锁内封口，锁外依次停并等退出：**Catalog**（协调/验证池/候选）→ **客户端**（预热、会话、音频、预览、模型资源、特效设备、投影、远端存储、执行器、区域 Bake）→ **服务端**（worker）→ **存储与根**（派生缓存、`StorageWriteBuffer.closeAndDrain`、`DatabaseWork`、CACHE 与 builtin；见[存储关闭](../model-management/storage/preferences.md#周期提交与关闭)）。失败挂 suppressed，结束恢复中断。

**证据与依赖**

依赖[模型管理契约](../model-management/overview.md#seam-contract)、[网络契约](../network/overview.md#seam-contract)、[支持状态](../../status/support-and-verification.md)。

### 有限工作调度与领域交接

**前置条件与输入**

#### 有限工作与发布

提交前固定输入建保留。各域独立有界，worker 遵**无反向等待拓扑**：在固定输入上连续执行返不可变结果，不阻塞等网络、宿主回调、owner tick、他 worker 或 Flight；客户端以扁平任务、轮询句柄与非阻塞队列交主线程 tick 按限排空。Catalog 协调线程为唯一例外（独立容量，可等 prune 许可与自有验证 worker，不占池/不持锁/不等 ACK）：

```mermaid
flowchart LR
    Coordinator["Catalog 协调线程：独立容量"] -->|可等待| Prune["Prune 许可"]
    Coordinator -->|可等待| Verify["自有验证 worker"]
    Verify -. "无反向等待（防死锁）" .-> Coordinator
    Coordinator -. "不等待 ACK" .-> Tick["主线程接纳"]
    Worker["占用有限工作容量的 worker"] -. "不等待" .-> External["网络、宿主回调或 owner tick"]
    Worker -. "不等待" .-> Dependency["其他 worker 或 Flight"]
```

拓扑仅限有界后台域，不限渲染汇合、启动验收或受控关闭等待。

**结果与保证**

#### 调度与领域终态交接

调度方只管排队领取运行，提交拒收归原负责方清理（网络见[传输接管与发送终态](../network/overview.md#传输接管与发送终态)）。接收方在窗口复核资格后单写提交再通知（通知败不回滚），拒收不改原终态。

#### 穿戴录制写出

`PhysicsRecordings` 主线程串行处理命令、[观察回调](../rendering/overview.md#穿戴物理调试叠加)与 tick。停收即撤观察不等写出，仅受控关闭取消并 join；断连保已接纳前缀后台收尾。每次启 `BELOW_NORMAL` daemon 独占流与统计，普通记录走有界 FIFO 另留单槽传终态；积压或诊断缺失在缺口前封口，关临时文件成功后发布（失败仅删临时文件）。前线程退后开新录制，发布与早停独立判（见[视觉物理录制与离线诊断](../../snapshot-release-notes/physics-recording.md)）。

#### 跟踪归属与结算

`RuntimeTrace` 按启动/客户端/逻辑服务端分域，worker 经 `TraceScope` 继承归属（预热归客户端，required 归启动）。**客户端日志窗显隐可手动控制**并跨世界保留，进动画调试时临时显示、退出恢复手动设置（按 capability 限临时 ANIMATION）；登录/跨世界重生/卸载世界清窗口与未报摘要并关旧面板。业务报告走宿主日志且 HUD 收同正文，摘要由诊断线程锁外发出，停服释未报窗口。

**所有权与时序**

#### 客户端资源调度

拉取分 `LOCAL_PLAYER`（本地玩家、显式选模 FULL、required）与 `BACKGROUND`（预热、假玩家、预览、他实体、独立任务），不入身份键。`ClientResourceScheduler` 划专用 worker 仅消费 `LOCAL_PLAYER` 隔延迟；Flight/共享准备支持未领任务单向提升不抢占；定时器不解码。

[必需默认](../model-management/client-resources/default-model.md)在服务和常规帧启动前就需要完整的设备结果。私有服务直接提供区域缓存与调度器，特效后台工作在启动期使用本地玩家队列。渲染线程在 `managedBlock` 中处理宿主任务，定时器延后投递下一批，每批沿用[外帧限额](../rendering/overview.md#特效设备服务)。若依赖 tick 或按服务单例查找执行器，启动将无法完成。

服务发布后，特效后台工作走普通后台队列。完成通知只续投[原目标的构建](../model-management/client-resources/overview.md#ready-与宿主交接)。关闭时先撤销在途申请并清理设备，再等已接纳的后台任务退出，最后关闭区域缓存，排空无需额外渲染帧。

#### 容量与线程策略

Catalog、客户端/服务端资源与动画池独立有界（取 native 物理核与 JVM 处理器较小正值）；native 渲染池独立限含调用线程总并发；服务端 worker 空闲可全退按需重建。客户端特效准备共用项数和暂存字节限额，覆盖后台工作、待交付结果和取消后尚未退出的任务。其余非音频工作按条目数、工作数、并发度与主循环发布预算控制。

自建线程全 daemon，入口经 `ThreadScheduling.entry` 施 OS 策略（Catalog 协调/后台资源/DB/临时编译低档，本地玩家/动画/网络 dispatch 正常；见[调用线程调度](../native-runtime/overview.md#调用线程调度)）。**关键前提**：低档线程子线程继承低档态且 `Thread.setPriority(5)` 不可恢复，正常池须由常规线程建。

**失败与拒收**

撤回未领任务归原负责方收尾，撤败不表完成；已领任务沿原路达终态。

**证据与依赖**

依赖[渲染契约](../rendering/overview.md#seam-contract)、[支持状态](../../status/support-and-verification.md)。

## 设计取舍

- **按寿命划域 + 无反向等待拓扑**：防断连误关共享资源，消饱和与关闭死锁。
- **本地玩家专用 worker**：隔排队延迟；代价是后台少一位，不消 I/O/锁/网络/GPU 竞争。
- **一次性预热 / JVM 退放弃优雅关闭**：前移加载、免卡顿；代价是提前耗资源与丢未提交态。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `ModelRuntime` / `ModelSystem` / `ProcessAssetPaths` | 单例、目录回退、有序关闭 |
| `ClientStartup` / `ClientModelService` / `StartupModelWarmup` | Required 验收、会话、tick 排空、预热 |
| `ServerModelService` / `ClientResourceScheduler` / `ThreadScheduling` | 服务端启停、队列隔离、daemon/OS 调度 |
| `RuntimeTrace` / `TraceScope` | 分域跟踪、归属传递、窗口结算 |

边界见[支持状态](../../status/support-and-verification.md)。
