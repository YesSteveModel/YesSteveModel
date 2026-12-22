# JNI 与内存边界

本页补充[JNI 能力与结果交付](overview.md#jni-能力与结果交付)的跨语言内存与所有权不变量。Java wrapper、派生 view 与 native backing 寿命分别判定。

## Buffer 传递

Zstd、Blake3 大块、图像探测解码、旧版导入与音频归一化均借 `NativeBuffer`：Java 传当前范围 direct `ByteBuffer` 切片并保活原 owner 至 JNI 返回，避免长任务持 critical array 阻滞 JVM GC。

- **数组例外**：Blake3 `computeSmallHash` 上限 4096 B（双端验长），与定长摘要同经 JNI region 读写。
- **同步借用**：双存储接口经 `BufferArgument`/`BufferInput` 传调用期视图，critical array 地址禁逃出调用窗。
- **所有权**：Zstd 分配交 `NativeStorage`，接收方关或转共享 owner；`Image.probe` 复用 `SharedNativeBuffer`，余输入探测后拷入独立共享存储，像素与压缩数据分管（见[Buffer 与所有权](../../development/infrastructure.md#buffer-与所有权)）。
- **归档与图片三态码**：`NativeArchive.getFile()` 借临时缓冲，下次覆写，跨次/异步须拷。`Image.nProbe` 写 `int[4]`（宽高 u32 转 `long`），探测与解码共用：`1` 成功、`2` 确定性媒体拒收、`3` 操作失败（`0`/未知归操作失败，仅成功采用输出）。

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

- **强类型采用**：`NativeObject` 承共享所有权；`CastOpaquePtr` 仅验空与类型不证存活，Java `get()` 先拒已关对象。调用前备 adoption 工厂，使构造/Cleaner 失败与正常关闭共用 exactly-once 释放。
- **Fence 与派生 view**：取裸地址或数组引用后，须在 `finally` 对**原 backing owner**施 `reachabilityFence`（仅 fence 派生 view 不防 Cleaner，且不替 `close` 互斥）。`AudioNormalizer.Result` 关后派生 view 即失效；legacy 验败即关，`acquire()` 建独立共享 handle；`serialize` 字节与源模型独立保活。
- **存储交付**：存储 wrapper 操作与 `close` 串行，`DatabaseWork` 排空后关；Java 接管结果拷贝具名字段后即关。结果头含业务状态、稳定失败类别与真实 `committed`；交付失败由 `StorageDeliveryException` 保留已知或未知提交事实，不伪造未提交也不自动重放。

## 共享 geometry

- `GeoModel` 构造成功后撤 `NativeBakedModel` 显式关权；运行期与存储各持强引用，序列化与渲染只读共享 backing，末强引用消失由 Cleaner 回收（未共享失败由回滚释）；已提取 `ModelState` 续保 backing。
- 跟踪回调随 backing 共享所有权在末 native 引用毁时触发；换 backing 时旧引用须留至 critical array 解 pin 后释，防 pin 期回调 JVM。

## 音频 checkpoint

- `OpusDecoder.Checkpoint` 为不可变共享值（无 `close`，淘汰仅撤引用）；每次 `restore` 返独占 decoder（播完显式关，失败留 cause 不静默回退）。
- 仅许在正常、未入 `endInput`/EOS 的完整 Ogg page 边界捕获（当前 page/PCM 排空、parser 入音频阶段，未齐 packet 拷字节不留借址）。同串行 worker 在不推进窗内查尺寸、预约预算并捕获，不跨进程序列化。

## 帧内借用

- `VertexBufferAccessor.ysm$reserve` 扩容返 `ReservedVertexRange`（可写裸址、非负字节容量与 backing anchor：Vanilla 保活宿主 `ByteBuffer`，Embeddium 转交同借用；无 NIO view，无关权）。
- 直写与 fallback 均传地址容量；fallback 复用堆外缓冲，worker 全返且成功后 Java 按本机字节序回放；合法空输出不读地址与矩阵。返回后对 anchor、consumer、矩阵与状态统一 `reachabilityFence`。
- **内存安全边界**：借用期再次 reserve、扩容、重置、释放 backing 或重入 renderer 会直接导致原生指针悬垂（UAF）或缓冲越界；仅计算成功后推进顶点数，返回即结束借用，anchor 可达不会延长借用窗口。姿态与 locator 借用见[资源与状态](../rendering/overview.md#资源与状态)。
