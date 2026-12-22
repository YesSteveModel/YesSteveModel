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

跨仓与转换不变量：
- **`NativeArchive.getFile()`**：归档复用借用缓冲，须在下次 extract 前消费或复制，禁入异步任务。
- **`v3` native 投影**：Java 将整文件读入有界 direct buffer 保活至同步 JNI 返回；native 流式解码（不持句柄、线程或全局态），经 `YSMLEGI\x01` descriptor（≤ 256 MiB）交 proto 与独立 payload 视图；Java 验协议与顺序后经共用前端写 `1/bytecode` 并算 `roaming_fields`，失败立关全部视图。
- **Raw 物理转换与跨仓登记**：`files.player.physics` 以 `physics` 角色入 capture 与未声明身份模型的 `aggregateHash`。编译复用同一份绑定态 FK 做预设展开与硬校验，高级与快捷条目共用刚体/关节配额（超限即止收集），输出只保留展开表与[有序物理来源](../../standards/model-schema/assets-and-validation.md#视觉物理)。有序来源按“安装初值（刚体/代理形状与位置/质量 → 链半径与扭转 → 关节扭转与摆动）”与“逐样本声明（顶层重力 → 刚体 → 代理 → 链 → 关节 → 距离关节 → 链连结）”两阶段跨仓登记，次序独立于 JSON 键序与最终下标；自动链缺合格支点整份拒绝。raw 目录与归档共用独立转换观察域，链惯量与诊断变更一并使旧命中失效，既有容器与 `v3` 投影不走此重转路径（作者格式见[资产与校验](../../standards/model-schema/assets-and-validation.md#视觉物理)）。

#### Raw 特效输入

`files.{player,projectiles[i],vehicles[i],arrow}` 可引用相对路径的特效 JSON（字段规范见[特效定义](../../standards/model-schema/proto/asset/model/data/effects.proto)与[资产与校验](../../standards/model-schema/assets-and-validation.md)）。每个基础纹理独立选择一次发光图：非空 `emissive` 路径优先（读错不回退）；否则有效 `origin_ver` 合法且主版本 ≥ 3 时在 `uv` 末扩展名前插 `_e` 仅查同目录同扩展名旁图（普通 raw 默认 `3.0.0`，历史入口沿用传入版本，均接受非空 `properties.origin_ver` 覆盖；无扩展名或未命中无图，命中无效则导入失败，发光引用不二次派生）。

[屏幕前置遍](../../standards/model-schema/assets-and-validation.md#模型特效)的两次引用可共用同一来源。捕获按路径和用途去重，准入按声明保留请求区间。折射、内建预设的空区间和多遍效果交错时，用区间回填[校验结果](../native-runtime/overview.md#无头着色器校验)，计划保留每次引用的可读范围、实际输出尺寸档与诊断来源。

[内建表面预设](../../standards/model-schema/assets-and-validation.md#内建表面预设)的参数求值顺序独立于 JSON 键序与设备偏移。转换时按固定字段表补全，正式准入用同一表核类型、顺序和默认值。MAIN 清单与绑定按字段和分量寻址，实例按计划提供的布局写入。预设没有可供反射的作者程序，布局来自固定字段表。模型逐骨归并显式隐藏后才判断用途，这使后声明的专用壳也能正确影响前面的选面与基础图依赖。

Capture 同步冻结目录观察与全部命中引用的原字节；复扫先用新转换观察域排除旧命中，再按[实际来源角色](../../standards/model-schema/manifest-and-identity.md#properties-与-modelhash)算身份；容器读取不再查旁图。特效图仅在[长边要求无损 ZTX](../../standards/model-schema/assets-and-validation.md#模型纹理尺寸)时转码；目标准备按实际选中皮肤校验静态格式、尺寸与完整 RGBA8 解码并随即释放像素，交给渲染的编码源独立保活。

**结果与保证**

#### 分层验证与发布

四层：preamble/CID → 精确身份 → Manifest 与引用闭包 → 消费时 payload。不可变 Manifest 为唯一事实，staging 重开验证通过再移交存储。实际来源准入由 resolver 决定：`direct` 须声明内嵌预览图（payload 消费时验，独立图不补足）；内部转换容器许缺图。

- **图像与媒体规范化**：[媒体编码](../../product-decisions/decisions/device-quality.md)在入容器前执行。raw 与历史转换先按[纹理尺寸规格](../../standards/model-schema/assets-and-validation.md#模型纹理尺寸)核实际头；命中 ZTX 尺寸条件时即使关闭可选压缩或输入非 PNG 仍走无损编码，败即拒源；纹理与受限非纹理图无损编码，其余非纹理图许有损。重开时 `ModelFileView` 从 Manifest 核角色并记最长边与 ZTX 状态（不预取像素）；消费时 `ChunkImageSource` 先核头再解码，导出前检查全部皮肤与目标纹理。
- **音频规范化**：raw 与 `v3` 共用 native codec 将 Vorbis 转 48 kHz 单声道 Opus、保留 Opus packet（未识别 raw 告警省略、`v3` 静默省略，损坏均败；导出直复制不重编码）。

**所有权与时序**

Staging 由存储方复核目录后创建，格式层借用输出 channel（[精确缓存](../model-management/storage/overview.md#精确缓存与持久工作)）。

**失败与拒收**

失败或被拒立关并清本次候选，不覆原文件或有效产物，保留读取/格式/基础设施故障分类。Raw 解析保模型内相对路径，转换索引随结果存逐条告警并在复用时由 Catalog 补当前模型地址。扫描诊断供 [`/ysm model errors` 与 `/ysmclient model errors`](../model-management/catalog/overview.md#手动重载与预览缓存) 写入日志（命令反馈仅返模型地址、模型内相对路径与公开摘要）；Molang 解析诊断仅随全局动画跟踪（初始值取 `YSM_TRACE_ANIMATION`）输出且命令不回放，日志写败不影响扫描或反馈。

### 预览取得与生成

**前置条件与输入**

命中直返编码字节不触 GPU；仅缺图申请目标 `lease`。目录、导出（借精确 Ready 或固定输入）与管理补图（仅用本次 fetcher）共用，均不回填 Catalog。

**结果与保证**

命名图按描述符校验交 RGBA8 像素，败即止；未声明命名图才查独立图，坏独立图按缺项。缺图产真实渲染图不用占位；编码后立关渲染像素并完整解码验证一次，存储接纳与同内容重开不重复解码。

**所有权与时序**

单预览从 probe 持名额，tick 观 `lease` 就绪交宿主渲染编码写出；worker 不阻塞宿主，取消迟到候选交客户端资源方清理。

### 导出批次与提交

**前置条件与输入**

`/ysm export <model> [extra]` 与 `/ysm export-all [reg]` 仅限服务端 level 2 管理员在集成服务端对当前已发布非 builtin 模型执行（独立服与 builtin 拒绝；`direct` 缺图禁发且不可经导出修复，见[导出决策](../../product-decisions/decisions/export-preprocessing.md)）。环境与权限校验先于读源与建输出；`export-all` 冻结命令接纳时的已发布集，逐项复核路径与身份（不静默切新版，中途移除或变更跳过）；`reg` 按整条目录路径区分大小写匹配 `*`/`?`（空串或无匹配成功为空集）。

**结果与保证**

单项失败不阻批次。Writer 留原语义、署名与有效作者图，仅缺作者图时采用缓存或真实渲染生成图并标注来源、不以占位图冒充；重算身份后重开暂存容器，逐个读取全部 target 定义并复用加载期静态物理校验，再重验正式程序、[自身 MAIN 声明与手臂字段名](../../standards/model-schema/manifest-and-identity.md#main-roaming-声明)，任一失败退出提交。Effect gate 内仅核原环境资格并原子替换保旧（atomic move 成后反馈或清理错不改判）。

**所有权与时序**

每集成服同时仅一串行批次（重入 `BUSY`，关 GUI 不中断）；停环境先关提交资格，收尾仅等不依赖 tick 或宿主回调的自有工作，无续跑态，已提交保留。

## 设计取舍

入口归一容器消下游分支；Catalog 直接解析省 capture 拷贝（前提来源稳定）；导出单批串行控驻留（代价吞吐受限且无续跑）。

## 实现与验证入口

| 组件 | 职责 |
|---|---|
| `AssetContainerReader` / `ModelFileView` / `ChunkDecoding` | 四层容器校验、Manifest 视图与按需解码 |
| `RawModelImporter` / `ModelParser` / `SourceReuseObservation` | raw/`v1`/`v2` 暖核对、直接解析、capture 与告警 |
| `LegacyModelImporter` / `LegacyFormalModelMapper` | `v3` direct-buffer、`YSMLEGI\x01` 映射与前端字节码 |
| `RawImageCompressor` / `SoundMedia` / `DirectContainerAdmission` | 图像/音频 native 规范化与 `direct` 准入 |
| `ClientPreviewGenerator` / `ModelExportService` / `ModelExporter` | 预览名额与 tick、串行导出批次与 effect gate |
