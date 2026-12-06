# 服务端资源保留

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

为服务端网络发送准备已校验编码 chunk 与有界独立预览图快照：申请即返独立 `BytesLease`，未命中后台共享读取，封包前从 Ready `BytesLease` 派生发送保留，避免受淘汰或会话退出影响。

## Seam Contract

- 发送字节与 `BytesLease` 保证：[发送字节取得与交付](#发送字节取得与交付)
- 图片替换或 reload 时新旧请求隔离：[图片替换与旧读取](#图片替换与旧读取)

### 共同规则

适用范围：“发送字节取得与交付”和“图片替换与旧读取”。

细化[新使用接纳与独立保留](../overview.md#新使用接纳与独立保留)，不承担权限校验、磁盘持久化或发送收尾。依赖[新使用资格](../sessions/overview.md#新使用资格)、[图片提交](../storage/overview.md#独立图片与提交资格)与[发送终态](../../network/overview.md#传输接管与发送终态)。

```mermaid
flowchart LR
    Auth["Sessions：请求授权"] --> Acquire["申请对应 chunk / 区域图片"]
    Acquire -->|立即持有| Lease["每请求独立 BytesLease"]
    Acquire -->|缓存未命中| Flight["可加入的当前 flight"]
    Storage["Storage：固定来源读取"] --> Flight
    Flight -->|发布 Ready| Lease
    Flight --> Ready["可复用的编码字节"]
    Ready -->|立即 Ready| Lease
    Lease -->|packet 建立独立保留| Dispatch["Network dispatch：发送结束后释放"]
    Replace["同区域图片持久替换 / 成功 reload"] -- "撤销旧加入与发布资格" --> Flight
    Replace -- "撤销旧缓存引用" --> Ready
```

#### 运行作用域与所有权

归进程级 `ModelSystem` 跨 game server 存续。单会话仅关自身 `BytesLease`；dispatch 接纳 packet 后独占发送保留释放权；淘汰仅撤缓存引用。Chunk 与独立图共用编码缓存预算（不含在途读/发送与对象头；超大/缺失/失败不入缓存）；末 interest 退出撤 flight 加入与发布资格，已启读取续占容量至结束；关闭封口 Pending 并等 worker 退出，已有 Ready `BytesLease` 独立存活。

### 发送字节取得与交付

**前置条件与输入**

每次请求前核授权，缓存命中不跳过。

**结果与保证**

申请即返 `BytesLease`（`Pending`/`Ready`/`Missing`/`Failed`/`Ended`，`Pending → Ready` 不换 `lease`）。Chunk 按 descriptor 校验；普通独立图仅保来自固定来源的有界完整快照，服务端不解码媒体。

**所有权与时序**

原 owner tick 观察并在退出关闭；封包先从 Ready `BytesLease` 派生发送保留再关申请用 `lease`。管理端可交入独立读取保留，于拒收、未启取消或读完释放（仅还预算，不阻塞/抛错/重入）。

**失败与拒收**

拒收直返 `Failed` 且不留后台工作；关 `Pending` 后迟到结果由资源方清理。

### 图片替换与旧读取

**前置条件与输入**

#### 图片失效与旧请求

图片缓存键区分区域与 `ContainerId`。进程内持久替换仅撤对应区域与键；显式 reload 成功撤全部独立图保留。

**结果与保证**

失效仅撤旧 flight 加入与发布资格：已等待者仍获完整旧快照，活动 `lease` 有效，旧 worker 退出才还容量，迟到旧读不回填缓存不误删新读。

**所有权与时序**

“可加入 flight 索引”与“全部活动 flight 集合（按对象身份）”分离；发布资格与写 Ready 缓存同锁原子完成。**锁序不变量**：`PreviewStore` 持久提交退出 effect gate 后、返回调用方前，再获运行时锁通知失效；运行时不在持锁期间回调 storage 或 session（关闭后为 no-op）。

## 设计取舍

Chunk 与独立图共用预算简实现但互相挤出；拆分可加入索引与活动集合避免失效提前还容量，代价是新旧读取短时并存。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ServerResourceRuntime` | 进程级字节保留（默认 64 MiB，tick 淘汰）、`pending` 与 `activeFlights` |
| `BytesLease` / `PreviewStore` | 单请求保留与 `retain` 派发；持久提交退出 effect gate 后发区域失效通知 |
