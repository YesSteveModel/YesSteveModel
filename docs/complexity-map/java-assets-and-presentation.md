# Java 资产与页面复杂度清单（AP）

本域的复杂度主要来自两类矛盾：一侧是多种输入格式（raw、归档、legacy）需在不改写用户来源的前提下统一收敛为按需验证的当前容器，另一侧是 GUI 页面短命交互、独立预览图缓存与显式导出需要和共享资源及会话寿命解耦。架构全貌见[资产管线总览](../architecture/asset-pipeline/overview.md)与[客户端展示总览](../architecture/client-presentation/overview.md)。

## 输入冻结、验证与来源准入

### AP-01 独立调用者冻结实际解析闭包
- **为什么存在**：builtin 与显式 export 需要分阶段消费同一份解析输入，且底层 archive 提取视图会被下一次读取覆盖（见 [NR-11](native-capabilities.md#nr-11-archive-提取缓存借用)）。
- **删掉会炸什么**：多阶段读取期间若外部来源变动或共享提取缓冲被复用，会产生前后不一致的模型闭包或损坏的媒体字节。
- **可简化条件**：若 archive 改为直接返回调用方独占字节且 builtin/export 合并为单阶段消费，可移除独立 capture 深拷贝层。
- **关键入口**：`ModelParser.capture`、`CapturedSourceData.freeze`、`RawModelImporter.convert`、[资产管线总览](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### AP-02 按读取对象分层验证
- **为什么存在**：入服与目录浏览不能预读全部模型内容，同时每个消费对象（metadata、manifest、chunk）都需按当前可信 descriptor 独立核验边界、编码、哈希与开发版本门禁。
- **删掉会炸什么**：取消延迟校验会把目录扫描变成全量 I/O；取消逐对象校验则会接受截断、错配或未授权内容，并混淆缓存普通 miss 与控制错误。
- **可简化条件**：只有放弃“按需分片消费”或允许容器在单次全量读取后直接入库，才能取消分层验证（与当前分发决策冲突）。
- **关键入口**：`VersionCompatibility`、`AssetContainerReader`、`ModelFileView.readMetadata`、`ChunkDecoding`、`PhysicsDefinitionValidator`、`RoamingFieldsClosure`、[容器与分层验证](../architecture/asset-pipeline/overview.md#分层验证与发布)。

### AP-06 转换 staging 与重开复验
- **为什么存在**：raw 与 legacy 输入统一投影到当前容器格式，且用户来源只读，转换写盘过程与可读成品之间需要原子交接边界。
- **删掉会炸什么**：转换器未抛错不代表写出的容器合法可重读；去掉 staging 与重开复验会把损坏半成品直接暴露给 converted 存储或目录候选。
- **可简化条件**：若格式写入器本身具备端到端自校验且写入目标具备原子替换语义，可评估省去二次重开，但仍需保留失败半成品清理。
- **关键入口**：`LegacyModelImporter.stage`、`RawModelImporter.convert`、`ConvertedObjectStore`、`ModelExporter.verify`、[转换与导出](../architecture/asset-pipeline/overview.md#导出批次与提交)。

### AP-07 实际来源准入与 Schema 分离
- **为什么存在**：容器 Schema 允许无内嵌预览图的合法文件，但产品策略要求直接加载的成品（`direct`）在读取 Manifest 时必须携带内嵌 preview 声明，而 raw、builtin 与 legacy 内部结果允许缺图。
- **删掉会炸什么**：合并为单一规则要么误拒合法的内部来源，要么放行缺图的 `direct` 成品；改用扩展名或 `origin_ver` 猜测来源会导致准入错判。
- **可简化条件**：若产品规则统一为“所有容器强制内嵌 preview”或“取消 `direct` 的内嵌 preview 门禁”，可直接删除独立的 policy gate。
- **关键入口**：`DirectContainerAdmission.requireEmbeddedPreview`、`ModelSourceResolver.resolve`、[转换与导出](../architecture/asset-pipeline/overview.md#预览取得与生成)。

### AP-10 多根展开与声明身份

同一处表达式可写入多段或多轴。按展开目标复制程序会重复执行有副作用的脚本，按文本合并又会吞掉分写的调用。因而[转换与准入](../architecture/asset-pipeline/overview.md#来源转换与内容准入)按声明位置保留程序和有序目标，几何与负载则逐根计算。独立制品已经给出展开结果，运行时无需恢复根列表。仅在所有目标都使用常量时才可省去程序绑定。

## 媒体规范化与策略

### AP-03 Raw PNG 的用途驱动重编码与失败回退
- **为什么存在**：压缩图片可降低分发与内存成本，但已有压缩格式（JPEG/WebP/AVIF）重编码会白损画质，且单张图编码 I/O 失败不应阻断合法模型的转换。
- **删掉会炸什么**：去掉格式门禁会二次有损压缩既有图片；去掉可处理 codec I/O 的回退会把可用模型变成转换失败。
- **可简化条件**：若统一规范为“原样直存、不做转换期重编码”或统一由外部工具链预处理图片，可整段删除（见 [Q-04](#q-04)）。
- **关键入口**：`RawImageCompressor.compress`、`ImageEncoder`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### AP-09 音频完整计价与分层验证
- **为什么存在**：Raw 对高码率 Opus 在保留（R）与转码（T）候选间做选择时需复用实际 writer 计算完整容器长度，v3 则由 native 直接交付已规范化的音频块；目录浏览只验 descriptor 与定位（M1），播放首块只拉 prefix，完整验证顺序送入全部块直至 EOF（M2），导出原样复制并重开复验。
- **删掉会炸什么**：用估算代替实际 writer 会选错 Raw 候选；把 M2 并入目录扫描会提前读完所有音频块；去掉统一表示会导致生产端与播放端帧结构分歧。
- **可简化条件**：若放弃 R/T 双候选切换或放弃按需流式首块定位，可大幅收窄候选计价与三层校验逻辑。
- **关键入口**：`RawModelAssembler`、`SoundMediaGeneration`、`SoundMedia`、`LegacyModelImporter`、`ModelExporter`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

## 页面需求、预览与导出

### AP-04 连续页面需求与迟到结果处置
- **为什么存在**：快速翻页、缩放与界面重建产生大量短命意图；需要在同一 `PageScope` 内对模型与图片做连续停留准入、循环游标公平配额、多卡共享图去重，并在连接或页面封口后拦住迟到结果、守住像素容量与物理释放权。
- **删掉会炸什么**：快速翻页会触发无界突发准备与纹理上传，界面缩放会反复重置等待，迟到回调会复活旧页面或造成图片与纹理泄漏。
- **可简化条件**：若宿主层直接提供带内容关联与引用计数的图片托管，可裁掉 `ResidentImages`；若页面不再支持高并发异步冷图与 3D 卡片，可大幅压缩配额游标与分组任务。
- **关键入口**：`ClientDemandCoordinator.PageScope`、`PageImages`、`CatalogPageFrame`、`GuiFrameTasks`、[页面运行时](../architecture/client-presentation/overview.md#页面与资源-owner)。

### AP-05 展示资格与独立 GUI 准备
- **为什么存在**：模型列表按配置与连续交互准备 GUI，离线自动准备只创建默认 body，停止交互后归还卡片安装并由原 owner 收尾已接纳准备。帧接收方先持独立 lease，页面在任务汇合后按 `installedRequest` 退役来源 anchor。纹理页入口复核精确 FULL Ready 并先交接中央预览。纹理页按资产访问资格独立准备 GUI target，持有下一候选的 Ready lease 后才重置截图实体，使相邻截图共用已准备的动画资源，并各自从新会话的首帧开始。
- **删掉会炸什么**：自动预览会误触发远端大资源拉取，或把未完成候选暴露给纹理入口，亦或在来源关闭时误杀当前帧仍在绘制的 lease 或泄漏缩略图 GPU 资源。
- **可简化条件**：若选模页改为纯静态图片卡片、取消卡片 3D 预览，可直接删除实时列表的独立 GUI target 准备、临时实体与悬停用途锚点。
- **关键入口**：`ClientDemandCoordinator`、`CatalogPageFrame`、`CatalogModelCardState`、`TexturePreviewBatch`、[页面主流程](../architecture/client-presentation/overview.md#页面需求与展示消费)、[纹理页缩略图](../architecture/client-presentation/overview.md#页面需求与展示消费)。

### AP-08 弱关联 preview cache 与完整 export
- **为什么存在**：独立预览图不能回写只读模型容器，因此只能按 `ContainerId` 弱关联缓存并复用服务端字节 runtime；同时离屏生成预览、严格提交补图与完整导出横跨客户端 tick、render owner、GPU 上传和持久化多阶段，必须由单一总准入托管容量与失效版本。
- **删掉会炸什么**：去掉独立 cache 会导致反复拉取预览图；回写原容器会破坏内容身份并引发目录循环；去掉版本门禁与总准入会导致旧像素覆盖新图或资源无界滞留。
- **可简化条件**：若源容器自身携带不可变 preview 且不需要运行时补图/离屏生成，可整段移除独立 `PreviewStore`、失效集合与跨 tick 补图链路。
- **关键入口**：`ClientPreviewGenerator.tick`、`PreviewStore`、`PreviewRepairBatch`、`ModelExporter.export`、[转换与导出](../architecture/asset-pipeline/overview.md#预览取得与生成)。

## 待确认问题

### Q-04
**用途驱动图片策略的视觉保真与成本收益尚未充分量化。** 当前 `AP-03` 与 [NR-17](native-capabilities.md#nr-17-legacy-图片的解码期表示归约) 在 codec 选择、尺寸阈值以及“编码成功即采纳（不做体积对比回退）”上缺少跨样本实测，且 raw 遇到编码失败回退原图，legacy 则终止该来源。后续调整前需基于已有 JPEG、细长小 PNG、RGBA32 与不同用途尺寸样本，同步对比视觉保真、产物体积与峰值内存。

### 页面准入与离屏预览实测缺口
- `AP-04`/`AP-05` 的连续停留初值、分级准入冷延迟、Busy 帧开销及实机反复翻页的纹理回收尚缺实机采样。
- `AP-05` 实时 3D 选模体验收益与 `AP-08` 离屏渲染冷热启动成本尚未实测，影响是否保留重型预览路径的判断。
