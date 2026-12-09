# Native 运行边界

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

Native 层是供 Java 调用的纯计算能力层，接收显式字节缓冲、几何数据、骨骼状态与输出区间并返回结果；模型来源、身份、授权、预算、存储业务规则、结果发布与对象寿命均归 Java 负责。受支持平台见[平台决策](../../product-decisions/requirements/req-platform-availability.md#reqplatform-availability)与[当前状态](../../status/support-and-verification.md)。

## Seam Contract

- 借用输入缓冲并接纳返回结果：[JNI 能力与结果交付](#jni-能力与结果交付)。
- 请求 native 消费者协作终止：[协作取消](#协作取消)。
- 获取硬件分档默认配置：[设备默认交付](#设备默认交付)。
- 为自有专属后台线程应用 OS 调度策略：[调用线程策略交付](#调用线程策略交付)。

### 共同规则

适用范围：本页四项契约。

- **单向分层**：算法模块聚合到最外层 JNI 共享库，不反向依赖胶合层，不在 native 建立第二套业务权威、session 或 cache。Storage 不暴露 DB 后端或原始错误码，查询交付独立值，交付失败与真实提交事实分别报告（见[数据库执行](../model-management/storage/overview.md#数据库执行)）。
- **Native ABI 准入**：全部 JNI 入口、共享内存布局、handle 与初始化配置共用全局 ABI。Java 在专用驻留守护线程（保活底层分配器，不承接业务队列）中先以临时 JNA 句柄校验导出 ABI 符号，通过后再 `System.load()` 完成注册并关临时句柄；`BindEntry` 仅绑定一次，空表、重复或失败直接终止准入（符号检查无法阻止 OS 加载或静态构造；见[ABI 索引](../../abi/maintenance.md#native-符号门禁)）。Native RAII 只保护未移交对象，派生 view 无关闭权，业务发布由 Java 负责方完成。
- **失败映射**：通用 JNI 包装将 C++ 错误映射为约定的 `false`/`null`/fallback/结构化结果，不依赖日志文本推断恢复；[默认模型例外](../../product-decisions/shared.md#condefault-failure-exception)仅限指定默认模型路径，硬件保守默认仅限[设备配置默认](#设备配置默认)。

### JNI 能力与结果交付

**前置条件与输入**

跨 JNI 只传 Protobuf 字节、显式 buffer 负责方或强类型 handle，不暴露 QuickBuffers message、Builder、cursor 或 allocator。同步借用与返回所有权输出严格分开；裸地址和 `jlong` 不证明资源存活（内存安全边界）。

三层校验协作：Java 保证逻辑范围、布局与调用期存活及并发前提；JNI 胶合层在载体转换后拦截未建立或已变化的条件；Native 仅在已接纳输入与输出容量内执行。

**结果与保证**

下图中实线表示所有权交付，虚线表示同步调用期借用：

```mermaid
flowchart LR
    Java["Java 领域 owner"] -. 明确范围与保活 .-> Call["JNI 同步调用"]
    Call -->|计算与验证| Native["native 能力"]
    Native -->|完整结果或失败| Adopt["Java adoption"]
    Adopt -->|成功才转移关闭责任| Owner["输出 owner"]
    Adopt -->|失败| Rollback["构造回滚"]
    Owner -->|原领域门禁| Publish["Ready、纹理或宿主提交"]
```

**所有权与时序**

输入负责方在同步 JNI 调用结束前保活；返回对象在 Java adoption 成功后才移交关闭权，wrapper/view/Cleaner 注册失败时由构造路径立即回收。`reachabilityFence` 必须施加于原 backing owner（仅 fence 派生 view 无法防 Cleaner 提前回收），且不防显式 `close` 与并发竞态。调用返回后借用地址即失效，跨调用须走独立保留或拷贝。详见[JNI 与内存边界](jni-and-memory.md)。

**失败与拒收**

Native 失败不提交领域状态；Java 按协议区分合法空结果、确定性拒绝与操作失败，采用失败立即释放未移交结果。

**证据与依赖**

依赖全局 ABI 门禁与[JNI 与内存边界](jni-and-memory.md)。

#### 视觉物理资产与实体世界

配对的 Java 声明与 JNI 表在同一次 `System.load` 中注册，`JNI_OnLoad` 同时初始化 Jolt 的分配器与类型。第一张带物理定义的玩家 FULL 纹理烘焙出 main 骨序后，`PhysicsSpecCompiler` 按此顺序生成私有 `CompiledPhysicsSpec` Protobuf 载荷。JNI 在同步借用窗口内解码并复制定义，返回的资产拥有独立 backing。磁盘几何缓存命中时使用读回的同一骨序。

描述符为配对 Java 与 JNI 的内部布局，准备时写入各刚体生效的 `disable_when_hidden` 值。资产格式保留作者的字段存在性，描述符中的缺省与显式 `true` 编码相同。[作者字段与停用语义](../../standards/model-schema/assets-and-validation.md#视觉物理)

每个准备结果只在首次成功采用后发布 `NativePhysicsAsset`。纹理构建和已发布目标各自持有准备结果的 pin，最后一个 pin 关闭 Java 资产句柄。实体世界在创建时取得独立原生引用，可在纹理目标退役后完成自己的释放。资产与世界都通过 `NativeObject.adopt` 接管，包装构造失败时归还刚创建的句柄。[客户端共享准备](../model-management/client-resources/overview.md#所有权与时序)

`NativePhysicsWorld.process` 借用完整的纯动画骨属性。原生先检查有限性，再检查物理绑定路径的缩放域（含 `[0.01, 100]` 累计轴极值范围），复用和等待插值也经过校验。骨尺度任一分量为零时，该骨及后代绑定的刚体均停用。正非均匀祖先缩放对 Mode 0 与 Mode 2 降级为体积守恒标量缩放，Mode 1 仍要求均匀缩放；负缩放、越界缩放或 Mode 1 非均匀缩放返回 `INVALID_INPUT`，并通过 `lastInvalidInput` 报告原因与源骨骼槽。隐藏且全路径尺度非零时，照常校验缩放域。

调试快照只在选中安装的实体执行窗口生成。JNI 按作者索引把模型空间的体、关节标架和测量值交给 Java，再复制两张按行存储的接触位图与有效标志。每张表最多 32 KiB。复位可交付几何，接触有效标志只由成功的正时间主步设置。Java 保留已验证的作者定义用于名称、材料和静态许可查询。命令、正文与 HUD 使用同一份只读值，生命周期由实体安装负责。[实体生命周期](../animation/entity-lifecycle.md#世界玩家视觉物理)

成功推进才返回本次新写入的稀疏增量，复位共用该资产的单位增量。跳步、输入无效和求解故障分别返回状态码。系统分配失败沿 `OutOfMemoryError` 传播。只读快照复制模型空间的实际形状尺寸与关节锚点，快照与骨增量均可独立于世界句柄存活。[主样本与恢复](../animation/entity-lifecycle.md#世界玩家视觉物理)

### 协作取消

**边界与权威**

通用 runtime 提供单向取消状态（`CancellationState`），JNI 适配为 `NativeCancellation`，不依赖业务或调度器；native 消费者自行决定检查点与收尾。

**前置条件与输入**

Java 通过 `borrow` 在同步回调中借出 handle（回调内不保留不销毁）；回调后仍需读取的 native 消费者须在借用窗口内主动取得独立共享所有权。

**结果与保证**

状态单向从“未取消”变为“已取消”，重复/并发取消幂等；取消返回后的检查必然可见已取消，并发重叠可能看到任一状态，支持多消费者共享。

**所有权与时序**

`borrow` 仅在进出回调时加锁增减计数（执行期间不持锁，取消可并发），退出时 `finally` 归还并 fence。`close` 先封口拒新借用，等已有借用退出后释放（不触发取消，不证明底层结束；已获独立共享保留的 native 消费者可继续读取）。`get()` 仅裸借用无门禁。

硬边界：借用回调内严禁 `close` 同一 wrapper（自锁）；重复关闭幂等；等待期延迟恢复中断；Cleaner 与 `close` 共用 exactly-once 释放。

**失败与拒收**

封口后拒绝新借用、取消与查询；JNI 失败显式抛异常不伪装未取消；取消信号不接管业务提交或资源释放。

### 设备默认交付

**边界与权威**

#### 设备配置默认

Native `ClassifyDevice` 执行只读硬件探测与[统一分档规则](../../product-decisions/decisions/device-quality.md#bcdevice-derived-configuration-defaults)（区分总 CPU 拓扑与渲染器可调度拓扑），Java 传入 JVM 最大堆字节数映射为默认配置。初始化顺序：加载 native → CPU 能力 → 配置 runtime → 发布标志 → 构造配置默认。

**结果与保证**

Java 首次构造配置默认时探测一次并缓存不可变进程级快照，两份配置共享，不再重探；提前访问或加载失败返保守默认且不后台重试。

**失败与拒收**

区分“探测失败/未知”与“合法低配”，均启保守默认；仅明确合法高配启高配默认。可选 API 动态解析，探测只读不改 SIMD/affinity。

### 调用线程策略交付

**边界与权威**

#### 调用线程调度

Java 选定职责与固定策略，native 仅修改当前调用线程 OS 调度属性。`NORMAL` 保留继承态；低档策略仅在 YSM 自有专属平台线程入口一次性应用，不套用宿主 executor 单项任务，且只读已发布初始化结果不反向触发加载。

**结果与保证**

统一“先查基线、再应用并读回确认”，不反向调高，不改进程 affinity/CPU Sets/native 渲染池：
- **Windows**：进 background mode 后恢复正常内存优先级；CPU 基线低于 `LOWEST` 仅做纯 CPU 调整报 `DEGRADED`；失败回滚不调高原本 `IDLE` 线程。
- **Linux / Android**：保留实时与 idle 调度器；`nice`/`BATCH` 不保证 `cpuset`/配额；避免依赖新 glibc 符号。
- **macOS**：QoS 仅表倾向，不保证份额。

`ThreadSchedulingResult` 如实区分 `APPLIED`/`DEGRADED`/`PARTIAL`（读回缺失不按默认处理），Java 单独归类入口不可用与报告非法。

**失败与拒收**

可恢复失败或诊断异常不吞 worker 循环，不叠加 Java 线程优先级 fallback。**关键前提**：正常优先级池须由正常线程创建，防继承低档 OS 状态。容量归属见[运行模型](../runtime/overview.md#容量与线程策略)。

## 设计取舍

- **显式调用期保活与 adoption**：增加 Java 包装责任，但根除裸指针失效与 Cleaner/`close` 竞态。
- **共享不可变 checkpoint + 独占 decoder**：省去业务引用计数与淘汰回调；代价是恢复时深拷贝状态并计入预算。
- **导出符号 ABI 门禁**：降低自举耦合；代价是维护 JNA 探针与跨平台符号导出。
- **仅对自有专属线程应用固定 OS 策略**：避免污染宿主线程；代价是高竞争下后台耗时可能拉长。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `NativeLibUtil` / `NativeRuntime` | 驻留加载线程、JNA 符号门禁、`System.load`、核数与设备分档快照 |
| `NativeObject` / `NativeCancellation` | 强类型 opaque handle 共享所有权、adoption 回滚与取消门禁 |
| `BufferArgument` / `NativeHeapBuffer` | 跨 JNI 缓冲借用描述符与原生堆 Storage 释放配对 |
| `Blake3` / `Zstd` / `Image` / `NativeArchive` | 哈希、压缩、图片探测解码与归档读取门面 |
| `AudioNormalizer` / `OpusDecoder` | 音频规范化、增量 PCM 解码与共享 checkpoint |
| `NativeBakedModel` / `NativeModelState` / `NativeRenderer` | 烘焙几何、帧状态与顶点输出门面 |
| `NativePhysicsAsset` / `NativePhysicsWorld` | 只读模型资产、独占世界、主样本与调试快照 |
| `ThreadScheduling` / `NativeLegacyImporter` | 自有线程 OS 调度应用；旧格式同步转换 |

内存与借用细则见[JNI 与内存边界](jni-and-memory.md)，平台验证结论见[当前状态](../../status/support-and-verification.md)。
