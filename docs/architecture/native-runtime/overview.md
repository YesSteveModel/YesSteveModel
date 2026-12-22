# Native 运行边界

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

Native 层是供 Java 调用的纯计算能力层，接收显式字节缓冲、几何、骨骼状态与输出区间并返回结果；来源、身份、授权、预算、存储规则、发布与寿命归 Java。受支持平台见[平台决策](../../product-decisions/requirements/req-platform-availability.md#reqplatform-availability)与[当前状态](../../status/support-and-verification.md)。

## Seam Contract

- 借用输入缓冲并接纳结果：[JNI 能力与结果交付](#jni-能力与结果交付)。
- 请求 native 消费者协作终止：[协作取消](#协作取消)。
- 获取硬件分档默认配置：[设备默认交付](#设备默认交付)。
- 为自有专属后台线程应用 OS 调度策略：[调用线程策略交付](#调用线程策略交付)。

### 共同规则

适用范围：本页四项契约。

- **单向分层**：算法模块聚合到最外层 JNI 共享库，不反向依赖胶合层，不在 native 建第二套业务权威、session 或 cache。Storage 不暴露 DB 后端或原始错误码，交付失败与真实提交事实分报（见[数据库执行](../model-management/storage/overview.md#数据库执行)）。
- **ABI 准入**：JNI 入口、共享布局、handle 与初始化共用全局 ABI。Java 在驻留守护线程（保活分配器，不接业务队列）先以临时 JNA 句柄验导出符号，过后再 `System.load()`；`BindEntry` 仅绑一次，空表/重复/失败终止准入（见[ABI 索引](../../abi/maintenance.md#native-符号门禁)）。Native RAII 仅护未移交对象，派生 view 无关权。
- **失败映射**：JNI 包装将 C++ 错误映为约定 `false`/`null`/fallback/结构化结果，不凭日志恢复；[默认模型例外](../../product-decisions/shared.md#condefault-failure-exception)仅限默认模型，硬件保守默认仅限[设备配置默认](#设备配置默认)。

### JNI 能力与结果交付

**前置条件与输入**

跨 JNI 只传 Protobuf 字节、显式 buffer owner 或强类型 handle，不暴露 QuickBuffers message/Builder/cursor/allocator；同步借用与返回所有权严格分开，裸址与 `jlong` 不证存活。三层校验：Java 保范围/布局/存活/并发；JNI 拦截未建或已变条件；Native 仅在已接纳容量内执行。

**结果与保证**

实线为所有权交付，虚线为同步调用期借用：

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

输入 owner 调用期保活；返回对象经 adoption 成功才移交关权，构造/view/Cleaner 失败立即回收。`reachabilityFence` 须施于原 backing owner（仅 fence 派生 view 不防 Cleaner，且不替 `close` 互斥）；调用返后借址失效。见[JNI 与内存边界](jni-and-memory.md)。

**失败与拒收**

Native 失败不提交领域态；Java 区分合法空、确定性拒收与操作失败，采用失败即释未移交结果。烘焙/物理拒收诊断附入异常（几何按源骨序/名，物理按烘焙骨序/下标），受 Java 跟踪开关控制且独立于 native 日志，不驱动恢复，`tryBake` 仅返可烘焙性。

**证据与依赖**

依赖全局 ABI 门禁与[JNI 与内存边界](jni-and-memory.md)。

#### 开发采集连接

按需连接的两次检查之间可以完成整轮断开重连。握手线程封住事件入口，等已进入的发布者退出，再清队并切换连接代。渲染线程遇封口直接放弃。JNI 用该代号核对 CPU 令牌及 GPU 事件，连接内新建的 GPU 上下文不跨连接重放，旧端点不会落入新轨。GL 查询和回收仍由[渲染线程](../rendering/effects-gl-state.md#开发观测)独占，原生侧仅转发数值，发布库不注册 GPU 桥。

#### 无头着色器校验

`NativeShaderValidator` 以单次目标闭包复用：调用方先核资源/配额/权限并传原始字节与声明最大输出（设备降级选项不放宽准入）；仅源码、接口、参数布局与输出约束全同才共享结果，诊断保目标/效果/阶段。前端首校验初始化，调用独占解析态，卸载先阻新调用再等退出；无需 GL 上下文，内建不依赖前端。同接口异私有输出变体共一次校验，各生描述。

两个前置遍共用入口签名，位置决定能读几张临时图。JNI 在校验和延迟组装两处都以位 4、20 表示连续可读前缀，中间位保留给贴图和签名。采样与尺寸查询共享权限。第二图单元取原生绑定清单中 2–7 的首个空位，满配用 8。声明决定单元，驱动优化掉的输入不引起重编号。

`prepare` 只交付已验片段与变体描述，不留原生句柄。Java 按各阶段最终 UTF-8 字节数预留暂存，并按同一 BLAKE3 摘要验证[区域源码](../model-management/storage/derived-artifacts.md#特效阶段源码)。摘要依次覆盖模板版本、变体、顶点长度与字节、片元长度与字节，整数均为小端 64 位。未命中时 `assembleVariant` 重拼并核验摘要与长度，再直接写入 Java 的两份定长数组。

表面预设共享内建组装入口。程序按覆盖来源和输出区分，扫描与真溶解只在固定参数块中切换。普通面和真溶解都采本次皮肤，Fresnel 专用壳省略基础图和材质裁剪。全屏程序也使用单元 0，因此[设备服务](../rendering/overview.md#特效设备服务)按链接后仍活跃的基础采样器识别皮肤依赖。单输出与双输出各自结算，固定块与采样接口失配只影响对应程序。

#### 特效几何与掩码

烘焙、可烘焙性检查与[几何缓存](../../abi/current.md#几何派生物身份)共静态选项。骨表按烘焙前序核原骨下标（空表=普通骨、组 1、无槽位 1；组 0 仅限隐藏基础面骨；槽位 1 存并集提取再筛；发光图仅判有无）。隐藏基础面/槽位 1/发光图仅为缺失面另留额外几何（静态隐藏不阻子树/locator）。`NativeEffectExtractor` 于[正文借用窗口](../rendering/overview.md#帧状态发布与借用)同步复制，末读/撤后复用关闭，失败清切片留正文发布。

- 槽位 1、表面与掩码共 40 B 模型空间顶点前缀（位置、逆转置法线、UV、RGBA8、u32 组号，独立发光与折射再加 16 B 同骨参数）。普通面沿分区语义、专用面双面，`012, 230` 逆时针正面于位移后剔除，局部包围盒仅覆位移前顶点。
- 表面在本次借用内按正文分区调制提交色，专用面也乘骨 Alpha。普通面和专用壳分开选骨。仅为独立发光等保留的全透明额外面不参与表面绘制，动态皮肤靠强制透明烘焙将面保留在普通分区。
- 内建发光按实写骨求界。无独立发光图时默认不发光，显式倍率与骨色须至少一对同通道非零，额外面还须有隐藏的基础面。有独立图时缺省倍率为白，骨 RGB 不着色，显式零仍覆盖默认。只按实际上传参数和骨色分别判零，避免极弱乘积在筛选时提前下溢。两路都要求骨 Alpha 非零，自定义程序不受这套筛选约束。
- 同时需要[多人轮廓](../rendering/effects-pipeline.md#多人轮廓)时，同一次提取附带实写面包围盒与 256 位组集合。两次绘制共用完整基础切片及一次顶点上传，只有多人索引遍查临时映射。提前过滤组会使本机丢失未着色的普通组。
- 掩码仅取基础面，按正文矩阵与提交颜色重剔除打包，按不透明两分区 → `translucent` → `translucent_culling` 与烘焙骨/面序输出；不透明用提交 Alpha、透明再乘本骨 Alpha，材质与裁剪取自本次实际绘制。

#### 视觉物理资产与实体世界

配对 Java/JNI 同次 `System.load` 注册（`JNI_OnLoad` 建 Jolt 分配器与类型）。首张带物理的玩家 FULL 纹理烘焙出 main 骨序后，`PhysicsSpecCompiler` 编私有 `CompiledPhysicsSpec` Protobuf（缓存命中复用读回骨序），JNI 同步解码复制返独立 backing。[作者字段与停用语义](../../standards/model-schema/assets-and-validation.md#视觉物理)

产出固定 `NativePhysicsAsset` 与含初值槽 `NativePhysicsTemplate`（占位值禁入世界）：准备期建拓扑、过滤表、写回序、唯一父边与静态形状/惯量；模板同步借初值解析独立配置（合成败 `ConfigurationFailure`，长/句柄错配为调用错）。构建与发布目标各持[共享准备](../model-management/client-resources/overview.md#所有权与时序) pin，末 pin 关准备句柄；世界持独立原生引用经 `NativeObject.adopt` 接管。

`NativePhysicsWorld` 同步借纯动画骨属性（[半频复用](../animation/entity-lifecycle.md#世界玩家视觉物理)不进 JNI），全量验有限性与物理路径缩放域（含 `REUSE`/`HOLD`/隐藏路径）。复位/推进按槽序拷[本轮参数](../animation/molang-runtime.md#调用许可与预算)至世界私有缓冲供全子步共用（动态重力三槽整体限长，换算溢出报 `INVALID_INPUT`）。缩放约束：零缩停用本骨及后代刚体；Mode 1 须正均匀，Mode 0/2 允正非均匀取体积等效标量；沿路径累乘各级最小/最大轴尺度，于绑定处检两积与等效标量入 `[0.01, 100]`（免逐帧分解矩阵），违约报 `INVALID_INPUT` 与 `lastInvalidInput`。

调试/录制快照仅在选中安装独占窗口生成：接触位图最多 2×32 KiB，复位/暂停改选无接触采样；录制以单次 `readRecordingSnapshot` 原子取调试值与阻尼前重力倍率（仅参与动态体可测，零重力为 0、余 NaN，禁交回后补查）。复位共单位增量，`processBorrowed` 首推进惰性分配世界自有缓冲且下轮可覆写——调用方须先撤旧样本，以样本身份非地址判帧（见[实体生命周期](../animation/entity-lifecycle.md#世界玩家视觉物理)）；OOM 沿 `OutOfMemoryError` 传播。

### 协作取消

**边界与权威**

`CancellationState` 经 `NativeCancellation` 适配为单向取消状态，不依业务/调度器，消费者自定检查点与收尾。

**前置条件与输入**

Java 经 `borrow` 同步回调借 handle；回调后需续读的 native 消费者须在窗口内自取独立共享所有权。

**结果与保证**

状态单向变“已取消”，重复/并发幂等；取消返后必见已取消，支持多消费者。

**所有权与时序**

`borrow` 仅进出加锁增减计数（期间不持锁允并发取消），`finally` 归还并 fence。`close` 封口拒新借、等在途退后释放（不触取消，独立引用可续读）；`get()` 仅裸借。硬边界：回调内禁 `close` 同 wrapper（自锁）；等期延迟恢复中断；Cleaner 与 `close` 共 exactly-once 释放。

**失败与拒收**

封口后拒新借用/取消/查询；JNI 失败抛异常不伪装未取消；取消不接管提交或释放。

### 设备默认交付

**边界与权威**

#### 设备配置默认

`ClassifyDevice` 只读探测硬件并按[统一分档规则](../../product-decisions/decisions/device-quality.md#bcdevice-derived-configuration-defaults)（区分总 CPU 与渲染器可调度拓扑）结合 JVM 最大堆映默认配置。初始化序：加载 native → CPU 能力 → 配 runtime → 发标志 → 构默认。

**结果与保证**

首次构造默认时探测一次并缓存进程级不可变快照（两份配置共享）；提前访问或失败返保守默认且不重试。

**失败与拒收**

“探测失败/未知”与“合法低配”均启保守默认，仅明确高配启高配默认；可选 API 动态解析，探测不改 SIMD/affinity。

### 调用线程策略交付

**边界与权威**

#### 调用线程调度

Java 选职责与策略，native 仅改当前线程 OS 调度。`NORMAL` 保继承态；低档仅于 YSM 自有专属平台线程入口一次性应用，不套宿主 executor 任务，不反向触发加载。

**结果与保证**

“查基线 → 应用 → 读回确认”，不调高，不改进程 affinity/CPU Sets/native 渲染池：Windows 进 background 后恢复正常内存优先级，低于 `LOWEST` 仅纯 CPU 调报 `DEGRADED`，回滚不调高 `IDLE`；Linux/Android 保实时与 idle 调度器，`nice`/`BATCH` 不保 `cpuset`/配额，避新 glibc 符号；macOS QoS 仅表倾向。`ThreadSchedulingResult` 报 `APPLIED`/`DEGRADED`/`PARTIAL`。

**失败与拒收**

可恢复失败或异常不吞 worker 循环，不叠 Java 优先级 fallback。**关键前提**：正常池须由正常线程建，防继承低档态。容量见[运行模型](../runtime/overview.md#容量与线程策略)。

## 设计取舍

- **显式调用期保活与 adoption**：增 Java 包装责，根除裸址失效与 Cleaner/`close` 竞态。
- **共享不可变 checkpoint + 独占 decoder**：省引用计数；代价是恢复深拷贝计预算。
- **符号 ABI 门禁 / 自有线程 OS 策略**：降自举耦合、免污染宿主线程；代价是维护 JNA 探针与高竞争下后台变慢。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `NativeLibUtil` / `NativeRuntime` / `ThreadScheduling` | 加载门禁、分档快照与自有线程调度 |
| `NativeObject` / `NativeCancellation` / `BufferArgument` / `NativeHeapBuffer` | Handle 共享回滚、取消门禁与缓冲借用 |
| `Blake3` / `Zstd` / `Image` / `NativeArchive` / `NativeLegacyImporter` | 哈希、压缩、图片、归档与旧格式转换 |
| `AudioNormalizer` / `OpusDecoder` / `NativePhysicsBinding` / `NativePhysicsWorld` | 音频解码/checkpoint、物理配置与独占世界 |
| `NativeBakedModel` / `NativeModelState` / `NativeRenderer` / `NativeEffectExtractor` | 几何烘焙、帧状态、正文顶点与特效切片 |

细则见[JNI 与内存边界](jni-and-memory.md)，平台见[当前状态](../../status/support-and-verification.md)。
