# Java 资产与页面复杂度清单（AP）

核心张力：多种只读输入（raw、归档、legacy）须收敛为按需验证的当前容器，同时 GUI 短命交互、独立预览图缓存与显式导出须与共享资源及会话寿命解耦。架构全貌见[资产管线总览](../architecture/asset-pipeline/overview.md)与[客户端展示总览](../architecture/client-presentation/overview.md)。

## 输入冻结、验证与来源准入

### AP-01 独立调用者冻结实际解析闭包
- **为什么存在**：builtin 与 export 分阶段消费同一解析输入，且底层 archive 提取视图会被下次读取覆写（见 [NR-11](native-capabilities.md#nr-11-archive-提取缓存借用)）。
- **删掉会炸什么**：读取期间来源变动或共享缓冲复用会产出不一致闭包或损坏字节。
- **可简化条件**：archive 改为交付独占字节且 builtin/export 合并为单阶段消费时，可删 capture 深拷贝层。
- **关键入口**：`ModelParser.capture`、`CapturedSourceData.freeze`、`RawModelImporter.convert`、[资产管线总览](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### AP-02 按读取对象分层验证
- **为什么存在**：入服与浏览不预读全量内容，各消费对象（metadata、manifest、chunk）按当前可信 descriptor 独立核验边界、编码、哈希与版本门禁。目录按 Manifest 判纹理尺寸并记最长边与[大图告警](../architecture/model-management/catalog/overview.md#纹理告警)，消费解码前再核图像头防描述符矛盾。
- **删掉会炸什么**：取消延迟校验退化为全量扫描 I/O；取消逐对象核验会接受截断、错配或未授权内容，并混淆普通 miss 与控制错误。
- **可简化条件**：仅当放弃按需分片消费、改为单次全量读取入库时可取消（与当前分发决策冲突）。
- **关键入口**：`VersionCompatibility`、`AssetContainerReader`、`ModelFileView.readMetadata`、`ChunkDecoding`、`PhysicsDefinitionValidator`、`RoamingFieldsClosure`、[容器与分层验证](../architecture/asset-pipeline/overview.md#分层验证与发布)。

### AP-06 转换 staging 与重开复验
- **为什么存在**：raw/legacy 在不改写只读来源前提下投影为当前容器，写入过程与可读成品间需原子交接与重开校验。
- **删掉会炸什么**：写盘未抛错不保证容器合法可重读；去 staging 与复验会把损坏半成品直接暴露给存储或目录。
- **可简化条件**：写入器具备端到端自校验且目标支持原子替换时可评估省去二次重开（失败清理不可省）。
- **关键入口**：`LegacyModelImporter.stage`、`RawModelImporter.convert`、`ConvertedObjectStore`、`ModelExporter.verify`、[转换与导出](../architecture/asset-pipeline/overview.md#导出批次与提交)。

### AP-07 实际来源准入与 Schema 分离
- **为什么存在**：Schema 允许无内嵌预览图的合法容器，但产品策略要求 `direct` 成品在读 Manifest 时声明内嵌 preview，而 raw/builtin/legacy 内部结果允许缺图。
- **删掉会炸什么**：单一规则要么误拒内部来源，要么放行缺图 `direct`；靠扩展名或 `origin_ver` 猜测会误判。
- **可简化条件**：产品统一为全容器强制内嵌 preview 或取消 `direct` 门禁时，可删独立 policy gate。
- **关键入口**：`DirectContainerAdmission.requireEmbeddedPreview`、`ModelSourceResolver.resolve`、[转换与导出](../architecture/asset-pipeline/overview.md#预览取得与生成)。

### AP-10 多根展开与声明身份
- **为什么存在**：单处表达式可写多段多轴，[转换与准入](../architecture/asset-pipeline/overview.md#来源转换与内容准入)按声明位置保程序与有序目标，几何与负载逐根展开，独立制品已固化结果，运行时无需反推根列表。
- **删掉会炸什么**：按目标复制程序会重复执行副作用脚本，按文本合并会吞掉分写调用。
- **可简化条件**：仅当全部目标皆为常量时可省程序绑定。

## 媒体规范化与策略

### AP-03 Raw PNG 的用途驱动重编码与失败回退
- **为什么存在**：压缩图片省流量与内存，但既有压缩格式（JPEG/WebP/AVIF）二次重编码白损画质，单图编码 I/O 失败不应阻断模型转换。
- **删掉会炸什么**：去格式门禁造成二次有损劣化；去失败回退令可用模型转换失败。
- **可简化条件**：规范改为原样直存或交外部工具链预处理时可整段删除（见 [Q-04](#q-04)）。
- **关键入口**：`RawImageCompressor.compress`、`ImageEncoder`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

### AP-09 音频完整计价与分层验证
- **为什么存在**：Raw 对高码率 Opus 在保留（R）与转码（T）间选型需复用实际 writer 计完整容器长，v3 由 native 交付已规范块；浏览只验定位（M1），播放首块只拉 prefix，全验顺序读至 EOF（M2），导出原样复制并复验。
- **删掉会炸什么**：估算替代实际 writer 会选错候选；M2 并入扫描会提前全量读音；缺统一表示致生产与播放帧结构分歧。
- **可简化条件**：放弃 R/T 双候选或按需首块定位可大幅收窄计价与三层校验。
- **关键入口**：`RawModelAssembler`、`SoundMediaGeneration`、`SoundMedia`、`LegacyModelImporter`、`ModelExporter`、[转换与导出](../architecture/asset-pipeline/overview.md#冻结输入与单向转换)。

## 页面需求、预览与导出

### AP-04 连续页面需求与迟到结果处置
- **为什么存在**：翻页、缩放与界面重建产生大量短命意图，须在同一 `PageScope` 内做停留准入、循环游标配额、多卡共享图去重，并在连接/页面封口后拦迟到回调、守住像素上限与释放权。
- **删掉会炸什么**：快翻触发无界准备与上传；缩放反复重置等待；迟到回调复活旧页或泄漏图片与纹理。
- **可简化条件**：宿主提供带内容关联与引用计数的图片托管可裁 `ResidentImages`；去高并发冷图与 3D 卡片可压缩配额游标与分组任务。
- **关键入口**：`ClientDemandCoordinator.PageScope`、`PageImages`、`CatalogPageFrame`、`GuiFrameTasks`、[页面运行时](../architecture/client-presentation/overview.md#页面与资源-owner)。

### AP-05 展示资格与独立 GUI 准备
- **为什么存在**：模型列表按配置与连续交互准备 GUI（离线自动仅默认 body），停止后由原 owner 收尾；帧接收方先持独立 lease，页面汇合后按 `installedRequest` 退役 anchor。纹理页核对精确 FULL Ready 并先交接中央预览，按访问资格独立准备 GUI target，持下一候选 Ready lease 再重置截图实体以复用动画资源。
- **删掉会炸什么**：自动预览误拉远端大资源、暴露未完成候选给纹理入口，或关闭来源时误杀在绘 lease 与泄漏缩略图 GPU 资源。
- **可简化条件**：选模页改为纯静态图卡、取消 3D 预览，可直接删列表独立 GUI target、临时实体与悬停锚点。
- **关键入口**：`ClientDemandCoordinator`、`CatalogPageFrame`、`CatalogModelCardState`、`TexturePreviewBatch`、[页面主流程](../architecture/client-presentation/overview.md#页面需求与展示消费)、[纹理页缩略图](../architecture/client-presentation/overview.md#页面需求与展示消费)。

### AP-08 弱关联 preview cache 与完整 export
- **为什么存在**：独立预览图不能回写只读容器，只能按 `ContainerId` 弱关联缓存并复用字节 runtime；离屏生成、严格补图与导出跨 tick、render owner、GPU 与落盘，须由单一总准入托管容量与失效版本。
- **删掉会炸什么**：去缓存反复拉图；回写容器破坏内容身份并引发目录循环；去版本门禁致旧像素覆新或资源滞留。
- **可简化条件**：源容器自带不可变 preview 且取消运行时补图/离屏生成，可整段移除 `PreviewStore`、失效集合与跨 tick 补图。
- **关键入口**：`ClientPreviewGenerator.tick`、`PreviewStore`、`PreviewRepairBatch`、`ModelExporter.export`、[转换与导出](../architecture/asset-pipeline/overview.md#预览取得与生成)。

### AP-11 世界特效的首次准备竞争
- **为什么存在**　FULL 首次发布等全部静态依赖有结论，换代还要重建存活目标。不同目标可共享程序或图像，等待位、后台暂存、在途链接和上传额度却各有归还时点。目标登记先持有全部依赖，再逐项轮转入队。否则轮到某目标前旧持有者退出，仍有需求的同一工作就会被撤销。满队保留位置，后台按序预留峰值，渲染线程轮换程序与图像的提交机会。
- **删掉会炸什么**　让小请求持续越过队首会使需要独占空池的大图永远无法开始。把暂存留到整个目标就绪，又会让最后一项等不到同一目标先前占用的字节。取消就归还预算也会漏算尚未退出的执行者。
- **可简化条件**　若能证明同时存活的全部清单都能入队，可去掉满队保位。每个工作仍需独立归还暂存，除非所有并发峰值也能同时容纳。固定内建结果只受有限的变体集合约束，可以跨目标复用。把作者程序也留到换代才清，会让常驻数量随切模次数增长。
- **关键入口**　`EffectResources`、`EffectPreparation`、[特效设备服务](../architecture/rendering/overview.md#特效设备服务)。

### AP-12 本机多遍的工作图与跨手部保活

本机项在 A 共同竞争名额，B 才能得到手部后的入口色。程序和图像先取得独立使用权，掩码和工作图按世界调用保活，重入会增加一整组活跃存储。释放挂接主色或深度的私有 FBO 会增加下次挂接成本，换来宿主重建附件后即使不再使用特效也能释放旧存储。

手部回调能重载资源，也能切换上下文。结果代防止旧计划继续绘制，[创建配对](../architecture/rendering/effects-gl-state.md#设备与附件)防止晚还时删除别处的同号对象。只有宿主能保证最后归还始终在原上下文，或为每个配对提供可靠的销毁交接，才能删去待清理批次。

[多人轮廓](../architecture/rendering/effects-pipeline.md#多人轮廓)与本机组号都需要完整的基础面和一张同规格整数图。复用切片可省重复提取与上传，复用图像则要求先结束多人合成，再清空并重建本机内容。若把两者合成一次写入，远端临时样式就可能被本机脚本当成角色组号。

第二遍读完第一图后，主合成仍能读到两张图。按尺寸就地复用会引入读写反馈。跨项和跨阶段的复用由[目标寿命](../architecture/rendering/effects-pipeline.md#目标寿命)约束。仅在下游不再读取某张图时，才有提前归还该图的空间。

本机链可在加权和光晕图的任意位置留下非零值。加权图能用同一区域约束清、写、读，光晕的线性取样会越过写区，下一次局部降采样前[整面清除](../architecture/rendering/effects-gl-state.md#设备与附件)免去跟踪历史写区，代价是逐层清除和 CPU 求界。改变光晕抽头、过滤或层尺寸时须同步重核[范围传播](../architecture/rendering/effects-pipeline.md#颜色和覆盖)。

## 待确认问题

### Q-04
**用途驱动图片策略的保真与成本收益未量化。** `AP-03` 与 [NR-17](native-capabilities.md#nr-17-legacy-图片的解码期表示归约) 在 codec、尺寸阈值与“编码成功即采纳”上缺跨样本实测，且 raw 编码失败回退原图而 legacy 终止该来源。调整前须按多用途样本对比保真、体积与峰值内存。

### 页面准入与离屏预览实测缺口
- `AP-04`/`AP-05` 的停留初值、分级冷延迟、Busy 帧开销与反复翻页回收缺实机采样。
- `AP-05` 3D 选模收益与 `AP-08` 离屏渲染冷热成本未实测，决定是否保留重型预览路径。
