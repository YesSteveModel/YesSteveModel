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

#### Raw 物理配置

`ysm.json` 的 `files.player.physics` 可指定一个相对路径。Capture 与正式编译都以 `physics` 为角色读取这份文件。对未声明身份的模型，文件的存在性与内容都影响 `aggregateHash`，因此可供 capture 校对正式编译所用的输入。

物理 JSON 的高级条目为 `rigid_bodies`、`joints` 和 `distance_joints`，含义见[视觉物理](../../standards/model-schema/assets-and-validation.md#视觉物理)。`shape`、`rotation_limit` 和 `spring` 写为带 `type` 的对象，枚举值均大小写不敏感。向量写为三元素数组，旋转允许单位四元数或度制欧拉角 `[rx,ry,rz]`，按内旋 ZYX 转换并保持各轴符号。角限位也使用度，编译写入弧度。刚度弹簧的每轴可选阻尼支持 `{"x":值,"y":值,"z":值}`、`[x,y,z]` 或单数值简写。高级 `joints` 与 `distance_joints` 的 `body_a`/`body_b` 除数字索引外，还支持引用文件内任意刚体（含 `colliders` 与 `chains` 自动命名体）的唯一 `name`。

快捷条目追加到高级刚体和关节之后。下例为纯动画骨 `head` 加一个代理，并从 `hair_1` 开始生成动态链。

```json
{
  "colliders": [
    {"bone": "head", "shape": {"type": "sphere", "radius": 0.15}}
  ],
  "chains": [
    {"root_bone": "hair_1", "radius": [0.045, 0.025], "pull": 0.4, "limit_angle": 40}
  ]
}
```

- `colliders` 支持 `sphere`、`box`、`capsule`，默认组 0，省略位姿时取绑定态枢轴和朝向。
- `chains` 的根骨为首个动态骨，直属父骨必须由纯动画驱动。`ignore_bones` 按子树裁支，`endpoint_offset` 位于保留叶骨的绑定局部空间。单支或有末端偏移的叶骨生成胶囊，分叉与其余叶骨生成枢轴球。
- 高级刚体、快捷碰撞器和链均接受布尔 `disable_when_hidden`。编译保留字段的缺省或显式赋值。每条链把字段传给各动态体和父锚，各刚体按自己的绑定骨判定隐藏。[默认值与停用判定](../../standards/model-schema/assets-and-validation.md#视觉物理)
- `radius`、`pull`、`spring`、`limit_angle`、`immobile`、`gravity` 与 `gravity_falloff` 均支持单值、`[起点,终点]` 和按位置递增的 `[[位置,值],...]` 曲线；位置为骨深度与最大保留深度的比值，超出曲线定义域时沿用最近端值。
- 链默认 Mode 2 和 `REST_POSE`，可用 `mode` 切换 Mode 1、`target_pose` 切换 `ANIMATION`。`immobile_type` 选 `WORLD`（默认）或 `ALL_MOTION`，后者以链根的动画父骨为参考。`limit_angle` 为圆锥半角，`twist_limit` 为度制 `[min,max]`，并支持 `restitution`/`friction` 材质覆盖。
- `collide_with_body`、`self_collision` 与 `inter_chain_collision` 默认开启，链间碰撞须双方开启。直接相连的链段默认屏蔽碰撞，`self_collision: false` 且 `inter_chain_collision: true` 通过自动分配 `non_collision_set` 实现而不独占 16 个碰撞组，代理和高级刚体的显式掩码仍生效。自动组优先尝试未占用组 `1..15` 再回退组 `0`，16 组和固定掩码无法表达其余碰撞关系时拒绝编译。
- `chain_links` 通过 `chains`（支持闭环 `loop`、`start_depth`/`end_depth`、交叉抗剪 `shear`）或 `pairs` 生成原生 `distance_joints` 约束，默认锚点取绑定态质心，与 `joints` 共享 1024 条总配额。

高级定义、快捷代理、链锚和链段共用刚体及关节配额。编译先计入高级条目、代理和每链一具锚体，再在收集每个保留骨时为该段预留一具刚体和一条关节。超限时停止收集，分组和链消息生成留到数量准入之后。

同一份绑定态 FK 同时供预设展开和硬校验使用。输出仅含高级定义。高级 Mode 2 缺少合格父支点时，`RawCompileResult` 按绑定骨报告告警，目录重用该编译结果的告警。作者声明的关节仍随模型提交。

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

Writer 留语义/署名/有效作者图，仅缺图补独立或生成图，重算身份后重开暂存容器。逐个读取所有 target 定义，复用加载时的静态物理校验，任一失败即退出提交。Effect gate 内仅核原环境资格与 atomic move，atomic move 成后反馈/清理错不改判。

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
