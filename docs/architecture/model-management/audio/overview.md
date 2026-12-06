# 模型音频

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

管理声音独立播放、顺序 chunk 读取与共享 PCM/checkpoint 保留：触发后核权限与活动预算，建独立播放与顺序读取，优先用共享不可变 PCM/checkpoint，缺口按需建私有解码器交付宿主输出。

## Seam Contract

- 资格校验与顺序读取：[播放接纳与顺序读取](#播放接纳与顺序读取)
- 后端接管、取消与终态：[后端接管与播放终态](#后端接管与播放终态)
- PCM 发布与活动预算：[PCM 保留与工作集](#pcm-保留与工作集)

### 共同规则

适用范围：“播放接纳与顺序读取”“后端接管与播放终态”和“PCM 保留与工作集”。细化[发布与使用的独立终点](../overview.md#发布与使用的独立终点)；触发归[动画声音](../../animation/overview.md#声音与宿主)，解码归[native](../../native-runtime/overview.md#seam-contract)，默认模型另遵[声音驻留](../client-resources/default-model.md#驻留与缓存)。动画结束不自动停已在播音频；公开 API 不露缓存/会话/宿主通道/native handle。

```mermaid
flowchart LR
    Trigger["Animation：声音触发"] --> Gate["当前权限 + 活动预算"]
    Gate --> Playback["独立播放实例"]
    Playback --> Cache["不可变 PCM / checkpoint"]
    Playback --> Access["对应媒体的顺序 chunk 读取能力"]
    Cache --> Cursor["私有播放游标"]
    Cursor -- "缓存缺口" --> Decoder["私有 decoder 恢复 / 解码"]
    Access --> Decoder
    Decoder --> PCM["准备好的 PCM"]
    Cursor --> PCM
    PCM --> Host["宿主输出"]
    Decoder -- "完整候选 + 仍有发布资格" --> Cache
```

#### 运行作用域与所有权

进程唯一音频后端在客户端运行时创建前冻结不可换。单播放独占游标、按需解码器、宿主 handle 与终态；共享缓存仅存不可变 PCM 与 checkpoint。

### 播放接纳与顺序读取

**前置条件与输入**

#### 接纳与读取

每次播放前复核当前权限（命中缓存同检）；普通准备期不预取尾块不预热 PCM。

**结果与保证**

读取能力绑精确表示与媒体项，仅顺序读、限并发未完成数与持有 token 数，不跨媒体复用；接纳后不依赖原准备输入或 fetcher。

**所有权与时序**

远端缺块在表示/chunk/fetcher 一致时共享 flight，末 interest 退出撤资格并取消传输。已验 chunk 接纳与封口串行：封口前未接纳由交付方关；通知回调在锁外执行，成则 token 移交消费者，败由交付方关；关读取拒新请求并撤待完成 interest，不影响已交 token。共享准备保留 Common 全部声音已验首块（按容器/非纹理态/区域/声音描述/chunk 表/用途隔离），末 pin 释放结束。

**失败与拒收**

新连接不入旧 fetcher flight，迟到旧结果自清 payload。

### 后端接管与播放终态

**前置条件与输入**

#### 后端能力契约

后端启动前注册冻结，接纳同步返 `Accepted`/`Rejected`，不在返回前回调结束。

**结果与保证**

外部后端接管读取、解码、控制、输出与 `terminal()`；公开接口用 `CompletionStage`，运行时维护共享播放表并在维护窗口消费终态。

**所有权与时序**

主动取消三步：① 封止新读/重启/接纳；② `playback.cancel(reason)`（返回前止新输出）；③ 撤未交付 interest 并关 `ChunkAccess`（已交 chunk 由末借用方关）。接纳失败不回退默认后端；取消抛错仍完成本地清理。

#### 播放终态

断连停全部活动播放留缓存；关运行时同时停播放清缓存（实体/target 退休不替代）。任何终止先封口（撤后续读/补 PCM/恢复/宿主提交/循环/缓存发布），再关宿主 handle，待 worker 借用结关解码器与 interest。外部后端全部收尾后触 `terminal()`；运行时逻辑结束即还槽位，迟到通知忽略。

**失败与拒收**

宿主音频线程只读已备 PCM，断粮直结不补静音不重播；单次失败不影响其他播放或已发布 PCM。

### PCM 保留与工作集

**前置条件与输入**

单 chunk 存完整 PCM（EOF 且帧数符声明），多 chunk 存首块 PCM + 不可变 checkpoint（排空首块且帧数一致）。默认后端 48 kHz / S16LE / mono PCM，源声道数入精确键。

**结果与保证**

Complete 直读不建解码器；Prefix 遇缺口从 checkpoint 恢复私有解码器；循环重建私有态，封口不再开新循环。

**所有权与时序**

#### 容量与物理结束

保留缓存与活动工作集分账：活动工作集计已备 PCM、候选与活动播放持有的 PCM/checkpoint（含热命中）；入缓存零拷贝转移内存；播放结同步还活动预算（worker 借用延后）；编码 `SharedBuffer` 关仅撤领域引用，底层随末强引用经 Cleaner 回收。两账本可重叠不可相加；外部后端不计入。发布同门禁复核 lookup receipt，失效/已有不覆盖。

**失败与拒收**

尾块败不撤有效前缀；候选超保留预算放弃入缓存，当前播放照常；分配/checkpoint 败直结不重试；淘汰不中断在用播放。

## 设计取舍

拆开私有解码器与共享不可变前缀使并发播放免共享游标复用解码；代价是 checkpoint 恢复、分段读取与独立活动预算。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ClientAudioRuntime` / `PlaybackAudioStream` | 登记播放与宿主 handle；维护游标、PCM 与按需解码器 |
| `SoundSource` / `VerifiedChunkAccess` | 保存媒体与首块资格，播放建独立顺序读取 |
| `AudioRetentionCache` / `AudioRuntimeCapacity` | Complete/Prefix 缓存（默认 64 MiB）与编码/解码活动预算（默认各 32 MiB） |
| Minecraft 适配器 | `isPlaybackStopped()` 转调 `isStopped()` 避重映射冲突 |
