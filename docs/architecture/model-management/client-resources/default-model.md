# Intrinsic default 的启动与驻留

上级契约：[客户端资源](overview.md#seam-contract)。

## 职责与边界

负责必需默认模型（intrinsic default）的启动期构建、唯一发布与全量内存驻留：服务发布前在私有候选内备齐全部必需 target、纹理、FULL 动画、表达式与声音，发布后不依赖磁盘或网络。

## Seam Contract

### 边界与权威

专服仅加载只读内存内容。进程全局仅发布一个 required intrinsic 槽位（`default`）；同源另发布普通 `builtin:default`，不凭哈希跨角色复用。

**声明过滤**：仅留可信内置且未标外部模组依赖的 Molang 函数声明（排除外部联动及全部第三方函数），AOT、身份、解释与 binding 共用。限制：仅约束声明本身，不追踪保留函数内部间接调用，不构成完整故障隔离。

### 前置条件与输入

内置源许引用被排除声明，intrinsic 绑为 missing/`UNSET`；普通模型借 default 动画仍用普通声明。[偏好](../storage/preferences.md#seam-contract)按角色隔离：无记录用普通 `builtin:default`，显式 intrinsic 独立保存，运行期回退不改偏好不授原目标 roaming 写权。

### 结果与保证

启动验源 `ModelId` 与内置清单，于私有候选内备齐必需 target、纹理、FULL 动画、表达式与 Common 驻留校验后对外发布唯一服务。不进模型列表 GUI，不单建 GUI 动画集（预览复用驻留 FULL）。普通扫描与[启动预热](../../runtime/overview.md#启动模型一次性预热)在服务发布后启动，不回滚默认发布；首次实体绑定仅建私有实例。

```mermaid
flowchart LR
    Raw["builtin raw / 可信声明接纳"] --> Private["私有 service candidate"]
    Private --> Targets["全部必需 FULL 目标，含静态特效结果"]
    Targets --> Resident["完整驻留及声音首块校验"]
    Resident --> Service["唯一服务发布"]
    Targets -- "失败" --> Close["关闭未发布候选并传播原因"]
    Resident -- "失败" --> Close
    Service --> Optional["普通 builtin 异步路径"]
```

#### 驻留与缓存

Builtin raw 直构内存容器；全部声音常驻内存，发布前完必需 target 声音首块校验保留。启动构建可读写派生缓存，运行期仅依赖内存，不依赖磁盘、网络或音频 LRU。

### 所有权与时序

常驻 `lease` 与普通模型按角色隔离，换连、淘汰或普通消费者退出都不影响它。启动期间[宿主任务队列](../../runtime/overview.md#客户端资源调度)推进特效准备。服务发布时沿用同一设备和全部准备结果。重载期间继续使用已驻留的基础资源，按 [FULL 换代规则](overview.md#ready-与宿主交接)恢复特效。

### 失败与拒收

特效程序或图像的局部设备失败只停用对应路径。必需资源构造失败则关闭未发布的候选及其设备。启动失败和 intrinsic 私有安装失败均传递原异常，不递归回退普通默认。

### 证据与依赖

落实[默认启动基线](../../../product-decisions/decisions/model-fallback.md#bcdefault-is-startup-ready-and-isolated)；关闭见[结束与替换](../../runtime/overview.md#结束与替换)，验证见[模型管理验证](../../../verification/model-management.md)。

## 设计取舍

前置准备与常驻到服务可达前换取兜底可靠，代价是启动同步准备与常驻内存开销。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `Collector.collectBuiltins` / `ExpressionHost.builtinOnly` | 筛无外部依赖内置声明并建独立 registry/ABI/binding |
| `CatalogSnapshot.intrinsicDefault` / `PublishedModelId` | 隔离 required 槽位并保留发布角色 |
| `ManagedContainer.openResidentDefault` / `ClientModelRenderTargetManager` | 构内存驻留容器；在[本地玩家队列](../../runtime/overview.md#客户端资源调度)采用候选、持 required `lease` 并兜底失败关闭 |

声明过滤限制见[动画已知问题](../../../status/known-issues/animation.md)。
