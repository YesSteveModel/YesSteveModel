# 资产管线

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

将目录、压缩包、历史格式与现有容器归一为当前 Asset Container 并产出分层校验视图；提供预览图取得/补生成及已发布模型显式导出。不做权限判断，不发布 Ready target。

## Seam Contract

- 来源转容器与准入：[来源转换与内容准入](#来源转换与内容准入)
- 预览取得与缺图生成：[预览取得与生成](#预览取得与生成)
- 已发布模型显式导出：[导出批次与提交](#导出批次与提交)

### 共同规则

适用范围：本页三项交接。Java 负责解析、语义组装、身份计算与写出；native 负责归档读、哈希、压缩、媒体编解码与 `v3` 解码。转换在调用方有限作用域运行，输入方保活至同步返回，媒体编解码不依赖客户端宿主。

```mermaid
flowchart LR
    RAW["Catalog raw / v1 / v2"] --> PARSE["Stable-source parse"]
    PARSE --> WRITE["Current container"]
    FROZEN["Independent capture callers"] --> CAP["Frozen capture"]
    CAP --> WRITE["Current container"]
    OLD["Legacy v3"] --> PROJECT["One-way conversion"]
    PROJECT --> WRITE
    DIRECT["Direct container"] --> READ["Container / identity / schema validation"]
    WRITE --> READ
    READ --> ADMIT["Actual-source admission"]
    ADMIT --> CATALOG["Catalog candidate"]
    READ --> EXPORT["Explicit export"]
```

规范见 [Asset Container](../../standards/asset-container.md)、[Model Schema](../../standards/model-schema/README.md) 与[模型兼容](model-compatibility.md)；依赖[存储](../model-management/storage/overview.md#seam-contract)与[客户端资源](../model-management/client-resources/overview.md#seam-contract)，差异见[格式问题](../../status/known-issues/format-and-schema.md)。

### 来源转换与内容准入

**前置条件与输入**

#### 冻结输入与单向转换

外部来源归一为当前容器。Catalog 按 `(区域, scope, 相对路径, 转换 profile, Schema)` 暖复用：`v1`/`v2` 核头 MD5；ZIP/7z 核成员名/大小/CRC（缺 CRC 冷转）；`v3` 用尾部提示；raw 核相对路径/类型/文件身份/大小/毫秒 mtime；暖命中读 metadata 败则冷转一次。冷转直接解析一次不预 capture（调用方与用户保来源稳定，[兼容前提](../../product-decisions/requirements/req-preserve-model-semantics.md#bcraw-and-legacy-formats-are-supported)）；Builtin 与独立 capture 可先冻结副本。历史格式单向转换，一经识别遇错即止不回退。

跨仓边界：
- **`NativeArchive.getFile()`**：归档复用借用缓冲，须在下次 extract 前消费/复制，禁入异步任务。
- **`v3` native 投影**：Java 整文件读入有界 direct buffer 保活至同步 JNI 返回；native 流式解码（不持句柄/线程/全局态），经 `YSMLEGI\x01` descriptor（≤ 256 MiB）交 proto 与独立 payload 视图；Java 验协议与顺序后经共用前端写 `1/bytecode` 并算 `roaming_fields`，失败立关全部视图。

**结果与保证**

#### 分层验证与发布

四层：preamble/CID → 精确身份 → Manifest 与引用闭包 → 消费时 payload。不可变 Manifest 为唯一事实，staging 须重开验证通过再移交存储。实际来源准入由 resolver 决定：`direct` 须声明内嵌预览图（payload 消费时验，独立图不补足）；内部转换容器许缺图。

媒体规范化跨仓边界（[设备质量](../../product-decisions/decisions/device-quality.md)）：图像仅入容器前经 native `ImageEncoder` 处理（已有合法有损直复用，纹理与低分/受限非纹理无损，其余非纹理许有损；raw 仅压 PNG 且可处理 I/O 错留原图，历史格式编解码败终止）；音频由 raw/`v3` 共用 native codec 将 Vorbis 转 48 kHz 单声道 Opus、保留 Opus packet（未识别 raw 告警省略、`v3` 静默省略，损坏均败；导出直复制不重编码）。

**所有权与时序**

Staging 由存储方复核目录后创建，格式层借用输出 channel（[精确缓存](../model-management/storage/overview.md#精确缓存与持久工作)）。

**失败与拒收**

失败/被拒立关并清本次候选，不覆原文件或有效产物，保留读取/格式/基础设施故障分类。

### 预览取得与生成

**前置条件与输入**

命中直返编码字节不触 GPU；仅缺图申请目标 `lease`。目录、导出（借精确 Ready 或固定输入）与管理补图（仅用本次 fetcher）共用，均不回填 Catalog。

**结果与保证**

命名图按描述符校验交 RGBA8 像素，败即止；未声明命名图才查独立图，坏独立图按缺项。缺图产真实渲染图不用占位；编码后立关渲染像素并做一次完整解码验证，存储接纳与同内容重开不重复解码。

**所有权与时序**

单预览从 probe 持名额，tick 观 `lease` 就绪交宿主渲染编码写出；worker 不阻塞宿主，取消迟到候选交客户端资源方清理。

### 导出批次与提交

**前置条件与输入**

环境与权限校验（[导出决策](../../product-decisions/decisions/export-preprocessing.md)）先于读源与建输出；从已发布 Catalog 冻结路径与身份，逐项复核不静默切新版。

**结果与保证**

Writer 留语义/署名/有效作者图，仅缺图补独立或生成图，重算身份重开验证。Effect gate 内仅核原环境资格与 atomic move，atomic move 成后反馈/清理错不改判。

**所有权与时序**

每集成服同时仅一串行批次（重入 `BUSY`，关 GUI 不中断）；停环境先关提交资格，收尾仅等不依赖 tick/宿主回调的自有工作，无续跑态，已提交保留。

## 设计取舍

入口归一容器消下游分支；Catalog 直接解析省 capture 拷贝（调用方保稳定）；导出单批串行控驻留（代价吞吐受限无续跑）。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `AssetContainerReader` / `ModelFileView` / `ChunkDecoding` | 四层容器校验、Manifest 视图与按需解码 |
| `RawModelImporter` / `ModelParser` / `SourceReuseObservation` | raw/`v1`/`v2` 暖核对、直接解析、capture 与告警 |
| `LegacyModelImporter` / `LegacyFormalModelMapper` | `v3` direct-buffer、`YSMLEGI\x01` 映射与前端字节码 |
| `RawImageCompressor` / `SoundMedia` / `DirectContainerAdmission` | 图像/音频 native 规范化与 `direct` 准入 |
| `ClientPreviewGenerator` / `ModelExportService` / `ModelExporter` | 预览名额与 tick、串行导出批次与 effect gate |
