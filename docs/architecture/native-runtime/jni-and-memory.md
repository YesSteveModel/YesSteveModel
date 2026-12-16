# JNI 与内存边界

本页补充[JNI 能力与结果交付](overview.md#jni-能力与结果交付)的跨语言内存与对象所有权不变量。Java wrapper、派生 view 与 native backing 寿命分别判定。

## Buffer 传递

Zstd、Blake3 的大块输入、图像探测与解码、旧版导入和音频归一化都借用 `NativeBuffer`。Java 传入当前范围的 direct `ByteBuffer` 切片，并将原 owner 保活到 JNI 返回。这样即使后台线程长时间压缩模型，JVM 也无需等它释放 critical array 才能回收堆内存。

- **数组例外**。Blake3 的 `computeSmallHash` 最多接受 4096 字节，Java 和 native 都检查长度。它与固定长度的摘要均通过 JNI region 读写。
- **同步借用**。仍支持两种存储的接口用 `BufferArgument` 与 `BufferInput` 传递调用期视图。Critical array 的地址不得逃出调用窗口。
- **所有权**。Zstd 将分配交给 `NativeStorage`，接收方负责关闭或转交共享 owner。`Image.probe` 复用 `SharedNativeBuffer`，其他输入在探测成功后复制到独立的共享存储。解码像素与压缩数据分别管理。[Buffer 与所有权](../../development/infrastructure.md#buffer-与所有权)说明切片和共享规则。
- **临时归档与图片三态码**：`NativeArchive.getFile()` 借用临时缓冲，下次提取即覆盖，跨次/异步须先拷贝。`Image.nProbe` 写 `int[4]`（宽高按无符号 32 位转 `long`），探测与解码共用三态码：`1` 成功、`2` 确定性媒体拒绝、`3` 操作失败（`0`/未知归操作失败，仅成功采用输出）。

## Opaque handle 与采用回滚

```mermaid
flowchart LR
    Native["native RAII 持有完整候选"] -->|所有 view 构造成功| Adopt["NativeObject.adopt"]
    Adopt -->|成功| Wrapper["Java wrapper 与 handle"]
    Adopt -->|wrapper 或 Cleaner 失败| Release["恰好一次释放状态"]
    Wrapper -->|显式 close 或 Cleaner| Release
    Wrapper -->|shared handle 保留| Backing["native backing"]
    Wrapper -. 派生借用 .-> View["payload 或 NIO view"]
```

- **强类型采用**：`NativeObject` 承接共享所有权；`CastOpaquePtr` 仅验空与类型不证存活，Java `get()` 先拒已关闭对象。调用前备好 adoption 工厂，使构造/Cleaner 失败与正常关闭共用 exactly-once 释放。
- **Fence 与派生 view**：提取裸地址或数组引用后，须在 `finally` 对**原 backing owner**执行 `reachabilityFence`（仅 fence 派生 view 无法防 Cleaner 回收）；fence 不替代并发 `close` 互斥。`AudioNormalizer.Result` 关闭后派生 view 立即失效；legacy result 校验失败即关闭，`acquire()` 建独立共享 handle；`serialize` 字节与源模型独立保活。
- **存储交付**：存储 wrapper 操作与 `close` 串行，`DatabaseWork` 排空后关闭。Java 接管结果负责方复制具名字段后即关闭；结果头仅含业务状态、稳定失败类别与真实 `committed`，采用/复制失败由 `StorageDeliveryException` 保留已知或未知提交事实，绝不伪造未提交或自动重放。

## 共享 geometry

- `GeoModel` 构造成功后撤销 `NativeBakedModel` 显式关闭权；运行期与存储层各持强引用，序列化与渲染只读共享 backing，最后强引用消失由 Cleaner 回收（未共享失败由构造回滚释放）；已提取 `ModelState` 可继续保活 backing。
- 跟踪回调随 backing 共享所有权在最后 native 引用销毁时触发；替换 backing 时旧引用须留至 JNI critical array 解除 pin 后释放，防 pin 期间回调 JVM。

## 音频 checkpoint

- `OpusDecoder.Checkpoint` 为不可变共享值（无 `close`，缓存淘汰仅撤引用），每次 `restore` 返回独占 decoder（播放结束显式关闭，恢复失败保留 cause 不静默回退）。
- 仅允许在正常、未入 `endInput`/EOS 的完整 Ogg page 边界捕获，且当前 page 与 PCM 已排空、parser 已入音频阶段；未凑齐 packet 须拷贝字节不留借用地址。同串行 worker 在不推进进度窗口内查尺寸、预约预算并捕获，不跨进程序列化。

## 帧内借用

- `VertexBufferAccessor.ysm$reserve` 扩容后返回 `ReservedVertexRange`（可写裸地址、非负字节容量与 backing anchor，Vanilla 保活宿主 `ByteBuffer`，Embeddium 转交同一借用；不建 NIO view，无关闭权）。
- 宿主直写和 fallback 都传地址与容量。fallback 复用堆外缓冲，worker 全部返回且输出成功后，Java 按本机字节序回放顶点。合法空输出不读输出地址与矩阵。Java 返回后对 anchor、consumer、矩阵与模型状态统一 `reachabilityFence`。
- **内存安全边界**：借用期间严禁再次 reserve、扩容、重置或释放 backing，严禁重入 renderer；仅计算成功后推进顶点数，调用返回即结束借用，anchor 仍可达不延长窗口。姿态与 locator 借用见[资源与状态](../rendering/overview.md#资源与状态)。
