# 模型资产数据流

例如，连接独立服的客户端首次看见使用某模型的玩家时，可能已从本机精确块缓存取得几何输入，只需向服务端补取缺失的纹理。模型装到实体上之后，第一次播放模型声音还可能触发新的块请求。要追踪一份资产，先看目录条目采用了哪份容器，再看本次消费需要哪些块。[系统主数据流](../README.md#主数据流) · [来源转换与内容准入](../asset-pipeline/overview.md#来源转换与内容准入) · [客户端资源](../model-management/client-resources/overview.md#seam-contract)

## 从来源文件到本地目录

普通目录扫描按来源格式选择读取路径，图中的 `converted` 是本机可重建的完整容器。

```mermaid
flowchart TD
    User["用户 model 目录"] --> Raw["Raw 目录、ZIP、7z<br/>历史 v1、v2"]
    Jar["jar 内置模型资源"] -->|普通目录扫描| Builtin["builtin"]
    Builtin -->|raw 目录| Raw
    Jar -->|启动时单独读取默认模型| Intrinsic["intrinsic default"]
    Intrinsic -->|直接解析| Resident["驻留内存的容器"]
    Resident -->|客户端启动| Full["准备必需 FULL 资源并驻留全部声音"]
    Resident -->|独立服启动| Server["持有只读模型内容"]
    User --> V3["历史 v3"]
    User --> Direct["当前容器 .mxc"]
    Raw -->|冷读取| Parser["Java raw 解析与组装"]
    V3 -->|冷读取| Legacy["Native 解码并转换为当前 Schema"]
    Parser --> Write["规范化媒体，写出 staging 容器"]
    Legacy --> Write
    Write -->|重开验证并提交| Converted[("converted 完整容器")]
    Raw -->|来源观察和转换版本匹配| Converted
    V3 -->|来源观察和转换版本匹配| Converted
    Converted -->|读取 metadata| Catalog["进程 Local Catalog 的普通条目"]
    Direct -->|直接读取 preamble 和 Manifest| Admit["校验布局、身份与内嵌预览声明"]
    Admit -.->|首次校验后可保存 metadata 前缀| DirectIndex[("Catalog 库中的 direct 校验证明")]
    Admit --> Catalog
```

同一份内置默认模型既以 `builtin:default` 进入普通目录，也以保留地址 `default` 提供 intrinsic default。[内置默认模型](../model-management/client-resources/default-model.md)

冷转换保留用户原件。直接提供的当前容器须声明内嵌预览，图片字节在读图时校验。内部转换容器允许缺图。集成服管理员显式导出时，才会从已发布的非 builtin 模型复制已验证内容、按需补图、重算容器身份并原子提交一份可直接分发的成品。[来源与暖复用](../asset-pipeline/overview.md#冻结输入与单向转换) · [目录准入](../model-management/catalog/overview.md#逻辑位置与接纳) · [导出决策](../../product-decisions/decisions/export-preprocessing.md)

## 从目录发布到客户端取得字节

| 部署                          | 谁读取来源、推进目录                                                   | 客户端如何取得内容                                      |
| --------------------------- | ------------------------------------------------------------ | ---------------------------------------------- |
| 集成服（integrated server）与房主   | 两端共享进程 Local Catalog，由客户端 tick 推进扫描。服务端在自己的 tick 采用目录、处理玩家权限 | 本地模式直接采用共享目录。启用协议会话时仍按服务端发布激活条目，可以在共享目录中命中具体容器 |
| 连接集成服的其他客户端                 | 房主的集成服发布目录。每个加入者另有自己的进程目录与缓存                                 | 加入者按自身本地来源和精确缓存探测，缺失内容向集成服请求                   |
| 独立服（dedicated server）与远端客户端 | 服务端 tick 推进本进程扫描并按玩家发布目录。客户端独立推进本机目录                         | 协议会话采用服务端目录，在客户端取块、烘焙并加载。显式本地模式采用客户端自己的目录      |

服务端发布条目的 `ModelId`、`ContainerId`、目录位置与访问策略，玩家选择沿独立消息传递。普通条目激活只需取得可用的模型表示。下图的块请求由后续 target 准备或声音播放触发；展示页按槽位取图，见下文。[目录推进](../model-management/catalog/overview.md#手动重载与预览缓存) · [模型会话](../model-management/sessions/overview.md#目录权威与内容激活) · [协议](../../standards/protocol-v1/README.md)

```mermaid
flowchart TD
    Local["本地模式或主菜单"] -->|采用普通目录条目| File["本地完整容器（direct 或 converted）"]
    Shared["集成服：客户端 tick 推进共享 Catalog"] --> Server["服务端按玩家发布目录"]
    Shared -->|房主采用本地模式| Local
    Dedicated["独立服：服务端 tick 推进自己的 Catalog"] --> Server
    Server -->|full / delta| Entry["客户端激活远端条目"]
    Entry -->|已激活或本地来源命中| View["可按需读取的模型视图"]
    File --> View
    Entry -->|本地候选用尽| Meta{"区域内有精确 metadata？"}
    Meta -->|有| View
    Meta -->|无| Prefix["请求并校验 preamble + Manifest"]
    Prefix -->|写入文件并提交精确索引| RemoteMeta[("Remote metadata")]
    RemoteMeta -->|成功后激活| View
    View --> Need["普通 target 开始准备，或播放需要后续块"]
    Need -->|本地容器按描述符读取并校验| Bytes["本次消费取得所需字节"]
    Need -->|远端来源| Probe{"内存或区域缓存有精确块？"}
    Probe -->|有| Bytes
    Probe -->|缺块且允许联网| Fetch["服务端核验用途和权限，按请求分片发送"]
    Fetch -->|客户端重组| Accept["按描述符验证存储表示，必要时解压"]
    Accept --> Bytes
    Accept -.->|后台尝试保存原编码及索引| Remote[("Remote 精确块缓存")]
```

激活时先找精确匹配。仅 `hash:` 身份允许在精确候选之后采用有来源证明的本地同模型表示。命名模型、远端 metadata 和联网请求均要求精确匹配。已激活的远端内容仍按块探测，同一区域内其他模型留下的块也可按完整描述符复用。离线探测遇到缺块返回 `Missing`。缓存区域随来源确定：全局缓存启用时接收全局来源和纯远端内容，其余使用实例缓存。[激活候选顺序](../model-management/sessions/overview.md#目录权威与内容激活) · [区域与精确缓存](../model-management/storage/overview.md#精确缓存与持久工作)

## 从 preamble 和清单定位资产

Preamble 回答“容器有哪些块、每块如何定位和校验”。它位于文件开头，包含容器属性、chunk 描述表和 verification。清单（Manifest）是随后的首个普通块，直接存放 Protobuf，回答“哪个 target、作者或声音引用了哪块”。远端 metadata 请求一次取得这两部分构成的连续前缀。块的存储编码与块内媒体的编码是两层，例如 definition 可用 zstd 压缩 Protobuf，纹理块可直接存放 PNG 字节。[容器布局](../../standards/asset-container.md) · [Manifest 与身份](../../standards/model-schema/manifest-and-identity.md)

```mermaid
flowchart TD
    P["Preamble：块名、位置、长度、编码与摘要"] -->|定位并校验 manifest 块| M["Manifest 清单"]
    M -->|target 的 definition 引用| D["blob-N · ModelData"]
    D --> G["几何与可选玩家物理"]
    D --> A["动画 animation_files"]
    D --> C["控制器 animation_controllers"]
    M -->|target 的纹理组| T["基础、normal、specular 图像块"]
    M -->|common_assets.strings_blob_id| S["blob-N · StringData"]
    S --> F["user_functions：函数名与函数体"]
    M -->|common_assets 中的声音描述| O["内含 Opus 首页，按序引用后续音频块"]
    M -->|info.language_files| L["各语言的展示文本"]
    M -->|作者的可选 avatar 引用| AV["作者头像图像块"]
    M -->|thumbnail_source 声明| TH["内嵌预览 thumb-button"]
```

动画与控制器随对应 target 的同一份 definition 传输。用户函数随模型公共 `StringData` 块传输。客户端可在取得这些块后按动画或函数分别加载。语言文件的文本直接进入清单，展示模型名称或译文时无需为此读取 `StringData`。[模型 Schema](../../standards/model-schema/README.md#逻辑组成) · [资产与验证](../../standards/model-schema/assets-and-validation.md)

## 按资产准备和加载

已发布的 Ready target 命中时，客户端直接取得内存 lease。需要新建远端 target 时，客户端先按用途核对**完整输入集合**：目标 definition、当前纹理所需的图像块、声明的 strings 块，以及每种声音的首块。离线只探本地，在线只请求缺失的块。凑齐这组输入后才查询或构造烘焙产物，因此磁盘里的 Bake 命中不能单独满足一次远端冷加载。[客户端资源准备](../model-management/client-resources/overview.md#申请与观察) · [目标分块规则](../../standards/protocol-v1/README.md#typed-model-distribution)

| 资产与容器表示 | 什么时候可能联网 | 哪些数据落盘或留在内存 |
|---|---|---|
| 展示文本：Raw 语言 JSON → `Manifest.info.language_files` | 随激活用的 metadata 前缀一并取得 | 译文随前缀保存，页面从内存清单取值 |
| 几何：target definition 中的 `GeoModel`、`Cubes` | 新建 target 时按需补 definition 和所选基础纹理 | 远端块可存入 Remote。普通几何冷烘焙用基础纹理像素生成运行对象，另存 Bake 派生物；暖加载校验并恢复该派生物 |
| 玩家物理：Raw 物理 JSON → 同一 definition 的 `physics` | 随 definition 取得 | FULL 玩家目标准备时用物理定义与 `main` 几何编译 native 物理资产，供实体安装使用。编译结果只在内存中保留 |
| 动画：`ModelData.animation_files` 保存轨道、表达式与关键帧 | 随 target 的 definition 取得，后续播放另一条已包含的动画无需单独下载动画 | definition 块可存入 Remote。未绑定动画输入有独立 Bake 缓存，按动画分块读取；实例的播放进度留在内存 |
| 控制器：`ModelData.animation_controllers` 保存状态、转移和动画引用 | 与动画共用同一个 definition 请求 | 控制器定义随模型块保存，运行时绑定控制器，实体状态机的当前状态留在内存。控制器程序按 GUI 或 FULL 用途准备 |
| strings 块：`Common.strings_blob_id` 引用模型共用的 `StringData` | target 准备按描述符取得整个公共块 | 原块可存入 Remote，解析后的函数输入可供不同 target 使用 |
| 用户函数：Raw 函数目录的 `.molang` → `StringData.user_functions[]` | 函数名与函数体随 strings 块一起传输，函数调用本身无需联网 | 区域 Bake 可保存未绑定程序输入及 FULL 的 AOT 制品。普通 GUI 从已取得的输入按需读函数体，解释绑定只在内存 |
| 基础与 PBR 纹理：图像描述符引用 `blob-N` | GUI 和 FULL 都取所选基础纹理。启动时 Oculus 适配成功才同时取已声明的 normal、specular | 远端收到的原编码可写 Remote。裸 RGBA8 按尺寸读取，PNG、JPEG、WebP、AVIF 解码为 RGBA8，`ZTX` 属私有扩展。解码像素和宿主纹理留在内存或显存 |
| 模型音频：Manifest 保存 Opus 首页与顺序块引用 | 准备 target 时取每种声音的首块；开始播放后，遇到 PCM 缺口才按需继续读该声音，远端缺块才请求 | Remote 可保存收到的编码块。target 保留已验证的首块。播放复用的 PCM、解码器 checkpoint 和私有播放游标均留在内存 |

Raw PNG 在入容器时按用途处理，模型纹理走无损策略；已有合法 JPEG、WebP、AVIF 可复用。Vorbis 输入转为 Opus，已有 Opus 先规范化，仅在可选转码制品更小时替换。联网传输使用已选定的存储表示。[冻结输入与单向转换](../asset-pipeline/overview.md#冻结输入与单向转换)

```mermaid
flowchart TD
    Source["已取得的 target 输入"] --> Geo["几何与基础纹理"]
    Geo -->|冷烘焙| Baked["内存几何"]
    DiskGeo[("Bake：普通几何")] -->|暖加载| Baked
    Baked -.->|普通几何冷结果可异步提交| DiskGeo
    Source --> Programs["动画、控制器、用户函数与设置程序"]
    Programs -->|冷提取| Input["未绑定动画与程序输入"]
    Input -.->|冷结果可异步提交| ADisk[("Bake：动画输入")]
    ADisk -->|暖加载| Input
    Input -->|普通 GUI| Gui["在内存按需解释"]
    Input -->|FULL 缺少匹配制品| Compile["本地 AOT 编译"]
    Compile -.->|冷制品可异步提交| AStore[("Bake：AOT 制品")]
    Compile --> Aot["加载并绑定到当前执行环境"]
    AStore -->|匹配当前输入与执行环境| Aot
    Source --> Physics["可选玩家物理：FULL 在内存编译"]
    Source --> Sound["校验并保留每种声音的首块"]
    Source --> Tex["解码所选纹理组件"]
    Baked --> Candidate["对应 target 的候选"]
    Gui --> Candidate
    Aot --> Candidate
    Physics -->|适用时| Candidate
    Sound --> Candidate
    Tex --> Candidate
    Candidate -->|渲染线程完成纹理交接| Ready["发布 Ready，消费者取得 lease"]
    Ready -->|FULL| Install["实体安装"]
    Ready -->|GUI| GUIUse["绘制预览"]
    Install -->|触发模型声音并通过权限检查| Play["复用 PCM 或顺序读块解码"]
```

三类 Bake 各自校验和提交，冷结果可先供本次使用。intrinsic default 的几何直接在内存烘焙。运行时的 AOT 加载结果、GUI 解释绑定以及纹理上传都在客户端完成。[派生物加载](../model-management/storage/derived-artifacts.md) · [宿主纹理交接](../model-management/client-resources/overview.md#ready-与宿主交接) · [音频播放](../model-management/audio/overview.md)

## 页面图像的传输与存储

页面先查当前请求可用的驻留纹理，命中即可展示。需要取图时，即使同在一页，回包去向也取决于请求的槽位。[页面与资源 owner](../client-presentation/overview.md#页面与资源-owner) · [帧准入与类型化交付](../network/overview.md#帧准入与类型化交付)

| 页面图像 | 本机探测与联网条件 | 接收端结果 |
|---|---|---|
| 作者头像 | 从 `info.metadata.authors[i].avatar` 取描述符。本地来源直接读图像 blob；远端先探精确块，缺块才请求展示页的 icon 槽位 | 校验收到的模型块，尝试异步写 Remote 原编码，解码用于页面纹理。头像缺省时没有图像引用 |
| 模型图标、GUI 前景与背景 | 图标读命名块 `thumb-icon`，前景与背景分别读 settings 引用的图像 blob；远端缺块均走 icon 槽位 | 与头像共用精确块读写路径 |
| Pack 封面 | 按完整目录地址、摘要、长度和格式匹配本机 Pack，有匹配则读 `ysm-pack.png`，否则请求 pack-cover 槽位 | 校验回包后在内存中解码、展示。封面回包只供内存使用 |
| 模型预览 | 内嵌图读 `thumb-button`；独立图按 `ContainerId` 查预览缓存。需要联网时两者均用 preview 槽位 | 内嵌回包只交付显示像素；有效独立回包可写独立预览缓存。具体分支见下图 |

## 预览图从哪里来，写到哪里

内嵌描述图片的存放位置，自动生成描述像素的来源。作者提供的缩略图随模型写入 `thumb-button`，清单标记为 `RAW`。导出时补入的缩略图也位于 `thumb-button`，标记为 `GENERATED`。两者在下次打开成品时走同一条读取路径。[命名图像与来源标记](../../standards/model-schema/manifest-and-identity.md#preview-与命名图像)

```mermaid
flowchart TD
    Request["页面需要缩略图，未命中驻留纹理"] --> Decl{"清单声明 thumb-button？"}
    Decl -->|有| Embedded["本地读命名块，远端优先探精确块"]
    Embedded -->|远端缺块| Reply["向服务端请求该模型的 preview 槽位"]
    Embedded -->|命中| Show["验证、解码并展示"]
    Reply -->|按原描述符校验原块或等价编码，只交付像素| Show
    Decl -->|无| Cache{"按 ContainerId 查独立预览缓存"}
    Cache -->|命中| Show
    Cache -->|本地内容缺图且需要补图| Render["客户端以默认纹理准备 GUI 主体<br/>渲染、读回像素并编码"]
    Render -->|普通本地展示| Show
    Render -.->|验证编码后尝试保存| Disk[("独立预览缓存")]
    Cache -->|远端已知缺图| Miss["返回当前会话的缺图结果"]
    Cache -->|远端未命中且尚未确认缺图| Ask["请求 preview 槽位，服务端查独立图"]
    Ask -->|有图| Valid["客户端验证并解码完整回包"]
    Valid --> Show
    Valid -.->|有效独立图可保存原编码| Disk
    Ask -->|ABSENT| Miss
    Valid -->|确定媒体损坏| Miss
```

声明的内嵌图损坏时，本次展示读取失败。开启 `ModelScreenEagerLoading` 时普通列表直接走 3D 展示或占位，跳过缩略图路径。[普通页面展示](../../product-decisions/decisions/selection-and-attribution.md)

显式管理补图与导出的提交位置不同。管理员查询服务端缺图清单后，客户端可复用自己已有的有效图，只有缺图才渲染；接收端以服务端独立缓存提交成功为准。集成服显式导出优先保留内嵌图，其次读源容器对应的独立缓存，最后才生成新图。[预览取得与生成](../asset-pipeline/overview.md#预览取得与生成) · [显式管理补图](../network/overview.md#显式管理补图)

```mermaid
flowchart TD
    Admin["管理命令取得服务端缺图项"] --> Client{"客户端有可用的已编码图？"}
    Client -->|有| Upload["上传编码图"]
    Client -->|缺图，按管理权限补取所需主体块| Draw["客户端取得默认纹理 GUI 主体并生成编码图"]
    Draw -->|管理补图| Upload
    Upload -->|服务端校验并持久提交| ServerDisk[("服务端独立预览缓存")]
    Export["集成服显式导出"] --> Existing{"源模型有有效内嵌图或独立图？"}
    Existing -->|有，优先保留内嵌图| File[("校验并原子提交新 .mxc")]
    Existing -->|缺图，用固定本地输入| Draw
    Draw -->|导出时内嵌新图| File
    File -.->|本次新生成才尝试保存，以源容器 CID 为键| LocalDisk[("本地独立预览缓存")]
```
