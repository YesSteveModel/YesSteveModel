# 本地模型目录

上级契约：[模型管理](../overview.md#seam-contract)。

## 职责与边界

发现本地与内置模型来源、逐项转换或校验，向进程发布唯一当前本地目录。后台扫描将健康模型逐项归并进候选快照，交主线程 tick 安装并通知订阅者，使健康模型尽早可用。

## Seam Contract

### 边界与权威

细化[身份与来源](../overview.md#身份与来源)，拥有本地候选发现、来源证明与唯一当前内容目录。

### 前置条件与输入

#### 逻辑位置与接纳

`CatalogLocation` 由公开根与相对入口组成（[公开目录地址](../../../standards/protocol-v1/README.md#公开目录地址)）。全局与实例 `model` 同参发现并保原始后缀；逻辑位置定区域与层级，真实路径仅供本轮读取，Auth 归服务端配置。

- **符号链接与重载边界**（[逻辑位置契约](../../../product-decisions/decisions/authoring-input-and-reload.md#bccatalog-links-preserve-logical-location)）：符号链接可用于扫描根、目录分组、pack 元数据及模型入口，但 raw 模型内部文件或子目录不接受链接（以控制输入捕获边界）。每轮从逻辑入口重解析，同层别名均参选，断链、环与非法内部链接仅拒绝受影响分支；修复本地输入不自动触发重载。
- **真实 `direct` 与内部转换**：`direct` 每次从文件读前缀验 preamble/CID 与 Manifest（含内嵌 preview 声明，payload 消费时验），字节一致可复用驻留表示且不持久化前缀；内部转换容器许合法缺图，独立 preview 不补足 `direct` 准入。
- **路径与 Pack**：按宿主真实名称段校验，非法位置入索引前拒且报错仅露最长合法逻辑祖先；Pack 按完整目录地址不跨根合并，损坏保旧展示。启动仅建缺席实例 `model`，不读旧 `custom`/`auth` 不搬原件。

### 结果与保证

```mermaid
flowchart LR
    Admit["接纳扫描：固定旧候选"] --> Discover["发现健康候选与完整性事实"]
    Discover --> Verify["逐项转换或目录校验"]
    Verify --> Merge["协调者归并成功项"]
    Merge --> Slot["最新完整候选快照"]
    Slot --> Tick["owner tick 安装并通知"]
    Discover --> Gate["最终观察 / 索引提交门禁"]
    Verify --> Gate
    Gate --> Final["最终候选 + 扫描结束状态"]
    Final --> Slot
```

- **逐项发布与冲突**：required intrinsic 独占槽位不受普通扫描影响；普通来源按本轮首个过检候选占 `ModelId`，后到同 ID 报冲突（胜出随并发完成序，路径与排序不赋优先级）。主线程可跳中间候选；订阅回调仅投递事实，单订阅失败不回滚。
- **按 CACHE 根收尾与有效底本**：收尾校验与索引提交按实际 CACHE 根分组，组失败不确认缺失删除且不阻他组。普通选择恢复先查 ID 再查完整地址；全部已配置非 builtin 根均有成功收尾底本时，双未命中才确认缺失。

#### 纹理告警

[固定规格](../../../standards/model-schema/assets-and-validation.md#模型纹理尺寸)不合格按来源失败。过检内容中任一边 `> 4096` 的纹理按模型内 blob ID 各报一次（取首个引用目标/皮肤/特效键定位）；冷转、暖命中与 `direct` 共用 Manifest 校验结果生成且不写入转换诊断，不依赖客户端设备能力。

#### 扫描进度投影

`ActiveScan` 发布不可变 `CatalogScanProgress`（[目录发布](../../../product-decisions/decisions/catalog-publication.md#bccatalog-defines-current-content)）：`DISCOVERING`（分母未知）→ 发现完毕定分母逐项推进 → 末项消费完进 `FINALIZING` → owner 接纳终态后清空；UI 每帧单次读快照防错位。

### 所有权与时序

#### 运行作用域与所有权

归进程：协调者独占本轮可变态，主线程 tick 安装不可变快照；客户端动画走[共享事实读写窗口](../../integration/overview.md#共享事实读写窗口)，远端激活跨线程读索引。替换仅撤自身强引用，已有 `lease` 保活旧内容，未接纳独占结果由扫描关。首批候选立即可归并，后续及最终归并受最小间隔节流。

显式关闭：封止发布 → 锁外取消并等生产者退出 → 清独占结果、撤共享引用、结未完成请求（[JVM 退出](../../runtime/overview.md#jvm-进程退出)不走此链）。

#### 手动重载与预览缓存

集成服主机执行 `/ysmclient model reload` 经进程内连接转调服务端 `/ysm model reload`（沿用服务端权限与预览失效）；经网络连服时仅重扫本机 Catalog。`/ysm model errors` 查逻辑服务端扫描报告；`/ysmclient model errors` 分列本机扫描、本机设备拒绝与当前获准远端诊断（切远端目录后本机部分仍取本机快照）；两者均不触发重扫，手动重载仅汇总计数与命令提示（Molang 降级不计告警，详情见[资源诊断](../../../verification/resource-diagnostics.md#模型纹理诊断)与[资产管线](../../asset-pipeline/overview.md#来源转换与内容准入)）。

专服由服务端 tick、集成服由客户端 tick 推进扫描；发起手动重载的 `ServerModelService` 在自身 tick 消费结果：成功先淘汰旧预览缓存并撤在途写资格再发回执（已领 `lease` 续读原图），忙或败保旧预览。

### 失败与拒收

目录忙直拒不排队，前置失败保旧目录。Worker 抛 OOM 致**整轮扫描失败**（防按单坏条目误删），保已发布健康项与旧有效内容。

### 证据与依赖

依赖[运行模型](../../runtime/overview.md)与[共享存储与清理](../storage/overview.md#共享存储与清理)；验证见[模型管理验证](../../../verification/model-management.md)。

## 设计取舍

逐项归并使健康模型免等最慢来源；代价是扫描期驻留多份候选快照与订阅通知开销。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `ReloadableModelCatalog` / `ActiveScan` | 维护唯一当前目录；归并校验结果并交主线程 tick |
| `CatalogIndexSnapshot` / `CatalogSnapshot` | 分别存候选来源证明与仅含已验证内容的目录 |
| `ResolvedContent` / `ModelSourceDiscovery` / `ModelSourceResolver` | 接纳后撤独占关闭权；来源发现、暖核对与校验 |
