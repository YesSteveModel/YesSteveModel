# 模型管理

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

将本地来源与远端目录接入统一内容与资源交付边界：存储供固定区域读写与持久提交，目录发本地内容，会话管权威与权限，选择/Roaming 建意图，需求推页面与实体使用，资源运行时交消费者独立 `lease`。

## Seam Contract

- 接纳目录/内容/Ready 后的保证：[内容接纳与投影交付](#内容接纳与投影交付)
- 消费者接管、归还与独立收尾：[新使用接纳与独立保留](#新使用接纳与独立保留)

### 共同规则

适用范围：“内容接纳与投影交付”和“新使用接纳与独立保留”。本级仅定子域组合，不设统一失败码表、全局状态机或全局关闭器：

| 责任域 | 交付结果 |
|---|---|
| [Catalog](catalog/overview.md#seam-contract) | 本地来源发现、验证与唯一当前目录 |
| [Sessions](sessions/overview.md#seam-contract) | 目录权威、使用权限与远端条目激活 |
| [Selection & Roaming](selection/overview.md#seam-contract) | 选择、有效 MAIN 字典、初值恢复与上报资格 |
| [Demand](demand/overview.md#seam-contract) | 页面与实体意图的资源取得与安装交接 |
| [Client resources](client-resources/overview.md#seam-contract) | 共享准备、Ready target 与独立 `lease` |
| [Server resources](server-resources/overview.md#seam-contract) | 已验编码 chunk、有界图片与发送 `lease` |
| [Storage](storage/overview.md#seam-contract) | 精确读取、固定区域与持久提交 |
| [Audio](audio/overview.md#seam-contract) | 独立音频播放、顺序 chunk 读与共享 PCM |

```mermaid
flowchart TB
    Demand["Client Demand"] --> Selection["Selection &amp; Roaming"]
    Demand --> Session["Model Session"]
    Demand --> Resources["Resource Runtime"]
    Selection --> Session
    Selection --> Resources
    Selection --> Storage["Storage"]
    Session --> Catalog["Local Catalog"]
    Session --> Storage
    Resources --> Catalog
    Resources --> Storage
    Catalog --> Storage
    Network["Forge / Netty 适配"] --> Session
    Network --> Selection
    Network --> Resources
```

作用域（[运行作用域](../runtime/overview.md#运行作用域与所有权)）：`ProcessResident` 含存储、本地 Catalog、必需默认与跨会话 Ready/Bake；`ClientSessionScope` 绑精确 `Connection` 持远端会话/激活/选择/需求/传输（结束撤活动音频与 Flight 归属）；服务端会话随连接结，分发随服关。必需默认败阻服务发布，普通走[模型回退](../../product-decisions/decisions/model-fallback.md)。验证见[模型管理验证](../../verification/model-management.md)。

### 内容接纳与投影交付

**前置条件与输入**

#### 身份与来源

两层身份：`ModelId`（业务）与 `ContainerId`（字节表示）；发布分 `IntrinsicDefault`（`default`）与 `Model(ModelId)`（含 `builtin:default`）。按[身份决策](../../product-decisions/decisions/model-identity.md)，仅具本地证明的 `hash:` 许同模型本地替代，命名与远端激活须精确 `(ModelId, ContainerId)`（[表示激活](../../standards/model-schema/manifest-and-identity.md#exact-tuple-与-representation-激活)），不向动画/渲染露为普通 hash。接纳锁实际来源与区域：远端 publication 独立保服务端路径与权限，缓存命中不赋权，`direct` 外部文件可随时变更。

**结果与保证**

各层独立（[分层验证](../asset-pipeline/overview.md#分层验证与发布)）：

| 交接结果 | 消费者可依赖边界 |
|---|---|
| 本地 Catalog snapshot | 过本轮检查的不可变目录；target 未必 Ready |
| 远端 publication | 已接纳身份、成员与权限；内容未必下载 |
| 远端 Ready content | 确定可消费内容与来源；未读 chunk 未验，target 未必 Ready |
| Target Ready 与 `lease` | 完成准备与宿主纹理采用，独立 `lease` 保活；实体未安装 |
| 实体安装 | 核对请求、profile、真实 subject 与私有 holder 完成绑定 |

### 新使用接纳与独立保留

**前置条件与输入**

后台完成不等于接纳：接收方先核请求、权限与精确 owner 再接 `lease`，拒收/取消由原 owner 关未移交结果，接收方仅还自身 `lease`。

**结果与保证**

Catalog 替换仅撤自身强引用，不关在用资源；消费者凭独立 `lease` 保活。

**所有权与时序**

`lease` 表用途，裸 target 强引用保活，淘汰仅撤缓存引用（[引用撤销与物理关闭](client-resources/overview.md#引用撤销与物理关闭)）。

#### 客户端对外状态的写窗口

客户端目录、会话、选模、需求与模型资源子系统只在客户端 tick 线程（Minecraft 主线程）的写窗口更新供动画与 GUI 读取的共享状态。`ClientModelService.tick` 依次接纳后台结果并推进各子系统。扫描、下载与资源准备可以和动画并行，后台工作完成不会直接改写这批读者看到的状态。详见[有限工作调度](../runtime/overview.md#有限工作调度与领域交接)和[共享事实读写窗口](../integration/overview.md#共享事实读写窗口)。

写窗口与世界动画、GUI 模型列表的[异步读窗口](../client-frame.md#执行权如何归还)互斥。异步安装只改实体私有状态。主线程在全部相关读者退出后才记录交付并归还共享 lease。主线程的写窗口不限于 tick 回调，两个 tick 之间也可能观察到[新的 Ready 目标](demand/overview.md#用途准备与安装交接)。

#### 发布与使用的独立终点

- **启动与切换**：必需默认就绪发服务，普通本地异步加载；远端期本地 Catalog 照常更新，退回主菜单写窗口采最新本地快照。
- **权限与音频**：新使用检权限，已接纳按各自契约存续（[连接撤销交接](../network/overview.md#连接撤销交接)）；[音频](audio/overview.md#接纳与读取)接纳即独立，实体/target 退休不中断，断连/关服按[播放终态](audio/overview.md#播放终态)停止。

## 设计取舍

拆开目录权威、异步工作与运行资源免目录替换触全局回收；代价是多独立终结时机且共享资源无同步回收硬时限。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ModelSystem` / `ClientModelService` | 装配进程级服务；按连接建 `ClientSessionScope` 并在主线程串行推进各子域 |
| `ModelFileIdentity` / `ModelRepresentation` / `ContentBinding` | `(ModelId, ContainerId)`、共享 `ModelFileView` 与来源/区域绑定 |
