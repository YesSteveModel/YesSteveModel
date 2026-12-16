# 派生物身份与加载

上级契约：[存储](overview.md#seam-contract)。

## 职责与边界

几何、未绑定动画输入与 AOT 制品各自建身份并原子提交：未绑定动画输入共用服务 GUI 与 FULL，接收模型从自身执行环境取程序引用（[精确身份](overview.md#精确身份与原子提交)）。

## Seam Contract

### 边界与权威

表达式暖加载依赖本地编译、本地消费来源保证；外部容器与消费源 chunk 按格式校验完整性。

### 前置条件与输入

#### 独立身份与原子集合

派生键不含 `ModelId`，仅覆盖精确容器内容与实际依赖输入：
- **动画输入**：固定区域内按 `(containerId, targetId, set)` 查找；`animation-input-v2` 名称索引分存原文件名与动画名，支持先索引后按需读块。
- **AOT 制品**：依已验证容器前缀、目标与动画集查找（普通模型纳入借用默认容器/目标/动画集），叠加宿主配置、冻结声明、主体绑定、事件目录、lowering 与引擎策略/除零/后端/Java 目标/各层 ABI；实际引擎包名入索引隔离开发与重定位包。
- **程序寻址**：逐段编码（`/` → `%2F`，`%` → `%25`）拼结构位置，冷编译、绑定与告警共用。
- **ABI 边界**：宿主用全局动画 ABI，引擎用独立引擎 ABI（[ABI 维护](../../../abi/maintenance.md#缓存与表达式制品)）；dev/snapshot 仅按完整版本串精确复用。

GUI 与 FULL 均先过资产访问门禁再查区域派生物（[申请与观察](../client-resources/overview.md#申请与观察)）；GUI 从动画输入按需解释，FULL/手部/中央预览按主体资格查 AOT（[执行用途](../../animation/molang-runtime.md#执行用途与主体资格)）。

### 结果与保证

每区域维护单 `Bake` 索引，几何、动画输入与 AOT 共用（本地/builtin/remote 共享）；仅记关联来源 CID 不存引用计数，未知覆盖不判无引用。`CACHE_GEOMETRY`/`CACHE_ANIMATION` 作分区版本，动画输入与 AOT 在 `ANIMATION` 下私有域隔离，经[持久替换与坏读](overview.md#持久替换与坏读)写独占位置。

暖加载信任：FULL 重建期望身份后核信封魔数、身份与精确文件长由 JVM 定义链接（冷编译同入口）；几何命中经固定 channel 验 manifest/expected/payload 交 native 解码，冷烘焙先构对象再异步落盘。

### 所有权与时序

每区域分持不可变动画输入与原始 AOT 缓存；AOT 向动画输入 store 申请；后台持久化各自保活不覆已交付内存结果，上层取消不撤已接纳存储任务。内置 default 留独立未绑定动画集，普通模型仅写自身动画并用默认命名空间建 fallback 索引（同名本地优先，读败回退默认）。磁盘动画集持名称表与 opener，局部读批共用 channel，单块坏仅结当阶段。命中与预留均向实际 CACHE 根登记 `(pool, fileId, instance)` 至 JVM 退出；淘汰仅撤 store 引用。

### 失败与拒收

FULL 命中信封、编码、生成类或 `MAIN` 字典损坏时仅退休该命中（内存按对象删，磁盘按 file ID + UUID 撤索引），每次准备至多冷编译一次；访问错、宿主故障与取消沿当次退出，致命错原样传播。

### 证据与依赖

依赖[客户端资源](../client-resources/overview.md#用途与派生物)与[执行用途](../../animation/molang-runtime.md#执行用途与主体资格)；验证见[模型管理验证](../../../verification/model-management.md)。

## 设计取舍

已验证容器前缀即可重建 FULL 身份，仅冷编译遍历闭包并核 Manifest 声明；绑定使用排序前源帧序号、轴与有序指令项，确保排序插值不破坏程序定位。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `RegionalBakeStores` / `BakeIndexStore` | 按 `CacheRegion` 持几何/动画/AOT store；精确键映整数 file ID（只读不建库） |
| `AnimationInputStore` / `ExpressionArtifactStore` | 同区域发布不可变动画集与原始 AOT（各自默认 16 项 LRU） |
| `ProgramSourcePath` | `program-source-path-v4` 结构编码及自身 MAIN 声明身份，隔离旧 FULL 同时复用未绑定动画块 |
| 池路径 | 文件位于所属库目录内的[独立文件池](overview.md#共享存储与清理)，本地与远端预览即使同根同号也不会共用文件 |
