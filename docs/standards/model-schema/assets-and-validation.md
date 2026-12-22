# 资产与验证

本页说明模型的各类 payload、跨 chunk 引用关系以及分层验证顺序。Wire 布局以 [ModelData Proto](proto/asset/model/ModelData.proto)、[StringData Proto](proto/asset/strings/StringData.proto) 及其 import 闭包为准。

## Chunk namespace 与引用

| Chunk type | Payload | 要求 |
|---|---|---|
| `manifest` | `Manifest` | 必需且非空 |
| `blob-N` | 由引用方决定 | `N` 为从 1 开始的十进制正整数 |
| `thumb-button` | 命名图像 | 是否存在由 thumbnail source 决定 |
| `thumb-icon` | 命名图像 | 是否存在由 icon source 决定 |

Blob ID 为 0 表示未设置；正整数 ID 必须唯一对应到 `blob-N`。Definition、字符串、图像和声音块共用同一个正整数 ID 空间。同一个 blob 允许被多处引用，但所有引用方对它的 payload 类型、图像 metadata 和用途的预期必须一致，不同角色不得共用同一个 ID（声音别名按后文的共享规则处理）。M1 读取方必须仅凭 Manifest 就拒绝跨角色冲突，无需提前读取实际 payload。

规范生产者直接存储未压缩的 Manifest，对 definition 与字符串数据可以使用 zstd 压缩，对媒体图像则直接存储对应格式的原始字节。本 Schema 未分配任何 flags bit，所有 chunk 的 `flags` 必须为 0。对齐规则完全沿用 Asset Container 标准，不附加模型专属限制。

## Image 与 PBR texture

[Image Proto](proto/common/image.proto) 中的 descriptor 通过 `blob_id` 引用数据块，并声明图像格式、宽、高和帧数。宽高必须非零；当前可移植 profile 只定义静态图像，`frame_count` 必须为 1，`frame_count = 0` 没有冻结语义。

Blob 图像的格式和尺寸取自 descriptor，其容器 chunk 的 `encoding` 可以为空；如果不为空，则必须与 descriptor 中的格式不区分大小写地保持一致。命名图像（`thumb-button` 与 `thumb-icon`）的格式直接取自 chunk `encoding`，宽高编码在容器 `decodeSize` 的高、低 16 位中，且两者都必须非零。

可移植 profile 支持以下图像格式 token：

| Token | Payload 语义 |
|---|---|
| `RGBA` | RGBA8；每通道 8 bit，像素按 R、G、B、A 排列且无行填充；从左到右、从上到下扫描，首像素位于左上角；总长度必须精确等于无溢出的 `width * height * 4` |
| `PNG` | 符合 [PNG Specification, Third Edition, W3C Recommendation 2025-06-24](https://www.w3.org/TR/2025/REC-png-3-20250624/) 的单个静态 PNG 数据流 |
| `JPEG` | 符合 [ISO/IEC 10918-1:1994, Edition 1](https://www.iso.org/standard/18902.html) 的 JPEG 编码图像；JFIF、Exif 包装与 metadata 子集尚未冻结 |
| `WEBP` | 符合 [WebP Container Specification](https://developers.google.com/speed/webp/docs/riff_container) 的完整 RIFF WebP 文件；只允许包含单个静态 VP8 或 VP8L 图像 |
| `AVIF` | 符合 [AV1 Image File Format v1.2.0](https://aomediacodec.github.io/av1-avif/v1.2.0.html) 的完整 AVIF 文件；只允许包含单个主静态图像 |

外部格式 payload 解码后，必须产出与 descriptor 宽高一致的 RGBA8 图像。读取方不得用文件扩展名替代格式 token，也不得猜测未知格式。颜色空间、ICC 配置、方向 metadata、alpha 转换以及尾随媒体字节策略目前尚未形成跨 codec 的稳定 YSM profile；生产者应输出已应用方向且不依赖外部颜色状态的静态图像，跨实现一致性测试则必须固定最终的 RGBA8 像素结果。

`ZTX` 是当前实现可见的私有扩展 token，其字节序、颜色空间、严格长度、版本演进和 fixtures 均未冻结。实现可以显式接受并上报 vendor extension 状态，但不得将含 `ZTX` 的模型标为 M2。

在 PBR 纹理组中，`uv` 必须存在，`normal` 和 `specular` 允许缺省。三者分别对应基础纹理、法线贴图和高光贴图；具体通道编码与 shader 解释规则尚未冻结，不能仅凭字段名承诺跨渲染器的逐像素等价。

可选的 `emissive` 随基础纹理选择，独立于 `normal`、`specular` 和 PBR 开关。容器读取方只使用 Manifest 中的描述符，不能从文件名推断旁图。目标级 `effect_textures` 由效果按键引用，与皮肤选择无关。两者都遵守上面的静态图像规则。

### 模型纹理尺寸

每张模型纹理的宽、高各为 1 至 16384，像素数至多 16,777,216。先按无符号值检查单边，再用宽整数计算单图面积。两张 8192 × 2048 和 2048 × 8192 的图可以共存。任一违规即拒绝整模型。

所有 target、所有皮肤的基础图、法线图、高光图、发光图和目标级特效图都参与检查，包括未选皮肤和已关闭效果的输入。几何 UV 参考尺寸、头像、缩略图、预览及 GUI 装饰图不在此范围内。

M1 只检查描述符。消费图像时仍须核对实际格式、静态帧与尺寸，裸 RGBA 按精确长度校验。新转换的纹理只要一边为 16384，即超过 WebP 编码上限，须使用原尺寸无损 ZTX，保留零 Alpha 下的 RGB。已封装的合法原图可原样复制。

## ModelData 与引用闭包

每个 target 的 definition blob 解析为 `ModelData`。其中 player target 至少必须包含名为 `main` 和 `arm` 的 GeoModel，projectile 和 vehicle target 至少必须包含 `main`，且所有 map 的 key 都必须非空。

`GeoModel` 作为 `ModelData` map value 中的字节做二次编码，`GeoModel` 内部的 `cubes` 又是序列化后的 `Cubes`。读取方必须逐层解析校验，不能把这两层字节当作不透明数据跳过。本 Schema 不定义省略 cubes 的独立索引消息。

## Geometry

几何 wire 结构见 [GeoModel Proto](proto/asset/model/data/geo_model.proto)，必须满足以下约束：

- 骨骼数量不超过 65536；骨骼名允许为空字符串，但在整个模型内必须唯一，重复的空名或非空名一律拒绝。
- 骨骼名以区分大小写的 `ysmGlow` 开头时，自身几何体初始采用满额自发光（方块/天空光照均为 `15`），不向子骨骼继承；其余沿用宿主光照。动态写入发光值（`0–15`，`-1` 恢复宿主光照）持续覆盖初值且不受前缀约束，直至新建动画实例；不移除方向光、受击覆盖或 shader 处理，不承诺泛光（bloom）。产品依据见[作者语义优先](../../product-decisions/requirements/req-render-model-consistently.md#ddauthoring-semantics-before-optimization)。
- `parent` 缺省或为空表示根骨骼，不指向空名骨骼；非空 `parent` 必须存在。父子关系图不能有环，且每根骨骼都能沿着父链到达某根根骨骼。
- `pivot` 与 `rotate` 各含三个有限数。`pivot` 采用模型像素单位，读取方在应用平移时换算为 1/16 模型单位；`rotate` 采用弧度。
- `debug` 缺省等同于 `false`，`cube_count` 缺省等同于 0。骨骼按列表顺序连续拥有 `cube_count` 个 cube，所有骨骼的 `cube_count` 之和必须恰好等于 `Cubes` 中的记录总数。
- 每个 cube 的 `face_count` 必须在 0 到 6 之间。
- `position` 是 xyz 坐标序列，长度能被 3 整除且最多包含 8 个顶点；数值已处于 YSM 模型坐标系，1 单位对应一个 Minecraft 方块。
- `uv` 是归一化的 uv 坐标序列，长度能被 2 整除。Schema 不强行将数值截断到 `[0, 1]`，以保留纹理寻址行为。
- 每个 face 恰好包含 4 个 position 索引、4 个 UV 索引和 1 个三分量法线（normal），所有索引都必须落在各自数组范围内。
- 索引顺序即该四边形（quad）的顶点顺序，读取方必须原样保留。Normal 是显式声明的面法线方向，当前 Schema 不强制其为单位长度，也不要求从顶点绕序（winding）重建。
- 所有的 position、UV、normal 和变换浮点值都必须是有限数（非 NaN、非无穷大）。

`GeoProperties` 只描述纹理参考宽高，实际纹理尺寸仍以 Image descriptor 为准。遇到数组长度、索引越界或骨骼层级非法时，读取方必须拒绝，不得自行修补模型。

## 模型特效

[EffectsModel](proto/asset/model/data/effects.proto) 只属于声明它的目标。效果按声明顺序保存，名称非空且在目标内唯一。每项只能选择一种主体。几何和流场折射须选择至少一根 `main` 骨，屏幕处理只允许用于玩家。基础隐藏和组号按目标共享，不能给同一骨指定不同的组号。显式组号限 1–255，未指定时普通骨取 1，隐藏基础面的骨取 0。单独声明组号不要求自定义着色器。

| 引用 | 校验约束 |
|---|---|
| 片段 | 每个目标至多 32 个表项，全部须有引用。表项保存入口类型、模型内相对路径和不超过 64 KiB 的 UTF-8 原文。零是合法下标。每次引用必须匹配入口类型 |
| 几何 | 必填片元入口和路由，可选顶点入口。缺省使用 `ALPHA` 混合和 `AUTO` 剔除。纯发光路由禁止 `WEIGHTED_OIT` |
| 屏幕 | 必填 `composite`，可依次在它之前引用 `temp`、`temp2` 两个 `TEMP` 入口。索引 0 与缺省不同。每遍只可采样或查询本项已完成的临时图，各遍场景色均为本项入口色 |
| 图像 | 流场、预设和自定义图像键均须在本目标的 Manifest 中解析。每个自定义效果最多绑定四个独立槽位，编号 0–3 不重复，每项须声明寻址、滤波和颜色空间 |
| 自定义参数 | 名称在效果内唯一，满足 GLSL 标识符规则并避开模板符号、`u_` 和 `ysm_` 前缀。按声明顺序计算的 std140 块不超过 1024 字节。默认值须与类型及分量数匹配，浮点量须有限，缺省用零或假 |

`resolution` 与 `resolution2` 仅可随对应前置引用声明。首图缺省为 `FULL`，单图也可选 `HALF`、`QUARTER`。双图时第一张须显式指定低分辨率，第二张缺省继承第一张，两张均只接受 `HALF` 或 `QUARTER`。按场景宽高分别除以 2 或 4 后向上取整。同一片段可重复引用，配额只计一份，但权限按位置独立校验。缺口、孤立尺寸、未知枚举与额外前置遍均拒绝。

`active` 和启动、动态参数程序只接受 Portable Program v1 的 `format = 1` 与 `bytecode` 分支。常量没有程序，其余参数每分量一个程序。这些入口只加入目标自身的 MAIN 清单，读取方还须验证本目标声明的 roaming 字段覆盖它们的依赖。

M1 只能核对 Manifest 中的图像描述和块角色。目标加载、完整验证和导出还须解码所需图像，检查骨名、片段引用、配额与程序编码，并按每遍实际可见的采样接口和阶段权限[无头校验](../../architecture/native-runtime/overview.md)。同一段源码在两个效果中可能只对其中一个合法。错误位置由当前引用的相对路径和作者行号确定。设备能力与本地开关不能豁免上述检查。

### 内建表面预设

玩家、投射物和载具的每项表面预设至少选择一根本目标的 `main` 骨，剔除缺省 `AUTO`。以目标全部 `hide_base_bones` 确定专用面，其余为普通面。用途按骨逐一验证，声明先后不改变归属。预设无作者片段引用，不占片段配额。

| 主体 | 骨骼用途与贴图 | 参数顺序 |
|---|---|---|
| `fresnel` | 可混选普通面与专用壳，仅普通面读取实际基础图 | `power`、`color`、`intensity`、`bloom` |
| `matcap` | 只选普通面，`matcap_texture_key` 以 COLOR、双线性、边缘钳位采样 | `intensity` |
| `dissolve` | 模式缺省 `SCAN`，只选普通面。模式 `DISSOLVE` 只选专用面，仍读取实际基础图。两者的 `noise_texture_key` 均以 DATA、双线性、重复寻址采样 | `progress`、`edge_width`、`color`、`intensity`、`bloom` |

正式参数表按上表完整保存字段名、类型、浮点默认值和对应程序。缺项、额外字段、换序及非法取值均拒绝。`color` 为 VEC3，RGB 分量各在 [0,1]，缺省白色。其余为 FLOAT。下列范围同时约束常量和程序的默认值。程序返回有限数时逐分量钳位，非有限数回退该分量的默认值。

| 参数 | 范围 | 缺省值 |
|---|---|---|
| `power` | [0.25,16] | 3 |
| `intensity`、`bloom` | [0,4] | 分别为 1、0 |
| `progress`、`edge_width` | [0,1] | 分别为 0、0.08 |

### 骨骼星芒

`star` 的 `points` 非空。每点须显式指定本目标 `main` 上的 `bone`，允许空定位骨和重复引用。每目标所有星芒合计至多 32 点，重复项按原顺序分别计数。引用不选择几何面，不要求皮肤或发光图，也不改变基础面的显隐。缺省 `shape` 为 `CROSS`，另可取 `HORIZONTAL`。

`offset` 缺省为空序列，等价于零偏移。指定时须有三个有限浮点数，表示相对 pivot 的编辑器像素坐标。几何中的 pivot 已翻转 X，偏移仍以编辑器轴存储。将 `(−x, y, z)` 加到该骨 pivot 后除以 16，即为应用骨变换前的模型空间点。

`parameters` 沿用[内建表面预设](#内建表面预设)的完整有序编码与默认值规则，依次为 `length`、`width`、`rotation`、`color`、`intensity`、`bloom`。前三项均为 FLOAT，后续三项沿用同名参数。形状与点位不接受参数程序。

| 参数 | 范围 | 缺省值 |
|---|---|---|
| `length` | 从中心至一侧尖端，0–128 目标像素 | 60 |
| `width` | 光刺全宽，0–8 目标像素 | 1 |
| `rotation` | 任意有限度数，按一圈归约，屏幕向右为零，顺时针为正 | 0 |

### 多人轮廓

`contour` 在本目标 `main` 的普通面上按原始骨骼组号选择，沿用[模型特效](#模型特效)的分组规则。正式 `groups` 是互异的 1–255 整数序列。未命中的组无贡献。空序列表示全选，raw 仅通过省略字段表达全选，显式空数组须拒绝。选择组不会把专用面恢复为普通面。

`style` 缺省为 `OUTLINE`，另可取 `AURA` 或 `RIM`。样式与选组固定。`parameters` 沿用[内建表面预设](#内建表面预设)的完整有序编码与取值规则，依次保存 `color` 和 `opacity`（FLOAT，范围 [0,1]，缺省 1）。仅 `RIM` 还须在末尾保存 `direction`（FLOAT，任意有限度数，缺省 −135°）。光向从像素指向光源，按[星芒](#骨骼星芒)的屏幕角度归约。轮廓没有发光倍率或片段引用。

## 视觉物理

`ModelData.physics` 仅属于 player target，当前只允许 `main` 键，引用同名骨树。空映射表示纯动画资产。形状和关节使用模型空间右手 Y-up 坐标，长度为米（1 米等于 16 模型像素），角限位为弧度，旋转以 `[x,y,z,w]` 四元数表示。刚体位姿相对绑定态骨，无骨刚体相对模型根。关节标架位于绑定态模型空间。

定义必须显式指定刚体模式、形状分支、位姿、碰撞组、非碰撞掩码、阻尼和材质。动态刚体另需正质量。关节必须指定两个刚体索引、锚点位姿、平移上下限和旋转限位与弹簧分支。向量与四元数各分量、形状尺寸、限位角及所选弹簧模式的系数均须存在。刚度模式各轴独立阻尼可省略，默认零。模型重力默认为 `[0,-9.81,0]`，`gravity_scale` 默认为 1，`immobile` 与 `gravity_falloff` 默认为 0。关节默认回正到 `REST_POSE`，`disable_collisions` 默认 `false`。

刚体、六自由度关节和距离约束的 `active` 可分别省略，缺省开启。约束还要求两端均参与。关闭不改变静态绑定、禁碰与父支点判断，也不免除任何声明的校验和求值。

[PhysicsModel.sources](proto/asset/model/data/physics.proto) 是有序调用表。每项含一个程序、一种作者量和至少一个目标。作者量唯一决定阶段。各阶段按原表顺序筛选，保留原下标。每项在所属阶段调用一次，按目标顺序分发结果。相同程序在不同项仍各调用一次。`ACTIVE` 与 `TARGET_POSE` 消费布尔值，后者为真选 `ANIMATION`，为假选 `REST_POSE`。其余消费 F32。

- `kind` 为 `MODEL` 时省略下标，仅可写重力分量。其余分别为 `BODY`、`JOINT`、`DISTANCE`，`index` 必须显式指向对应数组，首项为 0。`field` 是展开后的直接量。仅重力、盒半尺寸、局部位置和六自由度弹簧各向量指定 `axis`，0、1、2 对应 X、Y、Z。
- 一个目标位置只能有一个来源。程序替代对应常量，必填分量可由程序满足，向量所属分支仍需保留。部分动态重力先按静态分量检查模长，合成后再整体限长。距离任一端动态时只延后上下限次序检查。动态回正始终要求两端绑骨。
- 每项的 `base` 全有或全无。缺省时直接使用结果，存在时先用各目标静态基值乘同一结果。基值必须有限且满足下表的域。不能用展开后的物理量乘倍率。未列出的直接量不接受基值。

| 作者量 | 目标与换算 | 基值域 |
|---|---|---|
| `CHAIN_RADIUS` | 写绑骨的 Mode 1、2 球或胶囊的 `RADIUS`，单项可混合这些体类 | 必须有，严格为正 |
| `LINEAR_DAMPING`、`ANGULAR_DAMPING` | 写 Mode 1、2 线、角阻尼，程序结果钳至 [0,0.9999]，每秒衰减率为 −ln(1−阻尼) | [0,1) |
| `GRAVITY_SCALE`、`GRAVITY_FALLOFF`、`IMMOBILE` | Mode 1、2 的同名字段 | 倍率可正可负，其余为 [0,1] |
| `CONE_HALF_ANGLE` | 仅 `CONE` 半角，程序使用度，常量仍为弧度 | [0,180] |
| `CHAIN_PULL`、`CHAIN_SPRING` | `ANGULAR_FREQUENCY_HZ` 取频率上限乘力度，`ANGULAR_DAMPING_RATIO` 取 1.5 减 1.35 倍 | [0,1] |
| `LINK_PULL`、`LINK_SPRING` | `FREQUENCY_HZ` 取 6 倍，`DAMPING_RATIO` 取 1.5 减 1.35 倍 | 前者 (0,1]，后者 [0,1] |
| `COMPRESS`、`STRETCH` | `MIN_DISTANCE` 取 L(1−压缩率)，`MAX_DISTANCE` 取 L(1+拉伸率)，窗口有动态端时，两端的 L 都取落盘锚距 | 前者 [0,1]，后者非负 |

**安装初始化。** 一次完整安装首次取得新物理输入并推进主动画时，在纯动画姿态完成后、该轮采样量之前执行以下声明。全部姿态来源共用一次成功结果。仅以正式表的目标、类型和分量校验，无需原始链。初值和逐样本量都先乘基值，再校验或钳位。结果、乘积与换算值必须有限。每个区间在两端齐备时立即判序，首错停止当前批次，初值错误使本次安装停用物理。可变中心也使用落盘的固定模型锚点与原长。

| 安装量 | 允许目标与结果 |
|---|---|
| `RADIUS`、`CHAIN_RADIUS`、`HALF_HEIGHT`、`HALF_EXTENTS` | 球和胶囊半径、胶囊半高、盒半尺寸。仅倍率量有基值。直接量也允许 Mode 0。结果须为正，半高例外，有限负值钳至 0 |
| `LOCAL_POSITION`、`MASS` | 有形状的 Mode 0 局部位置，Mode 1、2 正质量 |
| `TWIST_MIN/MAX`、`SWING_Y_MIN/MAX`、`SWING_Z_MIN/MAX` | 两种角限的扭转端点，或仅 `SWING_TWIST` 的独立摆动端点。程序按度钳至 [−180,180] 后转弧度。保留对应限位分支和所有静态端点 |

其余量按采样执行。只有 `CHAIN_PULL` 来源可声明 `max_pull_frequency_hz`，取 (0,15] Hz，缺省 5 Hz。力度和回弹各在换算前钳至 [0,1]。落盘的常量频率已经是 Hz。

其余直接量按同名字段使用。刚体线角阻尼仅允许 Mode 1、2 动态赋值，材质仅允许有形状的体动态赋值。六自由度刚度分支的轴阻尼使用 `LINEAR_SPRING_DAMPING` 和 `ANGULAR_SPRING_DAMPING`，与刚体阻尼区分。弹簧程序只能写入所选分支。未识别的量、分支错配、目标越界或残缺均拒绝。

刚体的 `disable_when_hidden` 可省略，运行时默认取 `true`。导出和重开保留缺省以及显式布尔值。祖先隐藏子骨，或绑定骨同时隐藏自身方块和子骨时，有效值为 `true` 的刚体停用。绑定骨或任一祖先的局部缩放各分量均有限且至少一项为零时，绑定刚体始终停用。无骨 Mode 1 使用模型根和单位尺度。

读取定义时执行静态校验。刚体最多 512 具，关节（`joints` 与 `distance_joints` 合计）最多 1024 条，重力模长至多 100 m/s²。所有浮点值必须有限，四元数经归一化后使用，退化四元数拒绝。线性与角阻尼均在 `[0,1)`，恢复系数、`immobile` 和 `gravity_falloff` 在 `[0,1]`，摩擦非负。形状各尺寸须为正，胶囊两端帽球心可重合，即 `half_height = 0`。限位逐轴满足下限小于等于上限，锥半角为 `[0,π]`，其余有符号角限位为 `[-π,π]`。弹簧系数、频率和阻尼比均非负。距离约束 `PhysicsDistanceJoint` 连接两具不同刚体且至少一端动态，要求 `0 ≤ min_distance ≤ max_distance`，可选软限位弹簧的刚度或频率为正、阻尼非负（缺省为硬限位），不提供 Mode 2 父支点资格。

`SWING_TWIST` 的三个闭区间独立校验。任一 swing 轴锁在 `−π` 或 `π` 时，raw 编译、导出及 M2 读取仍保留作者声明的三个区间。

`additional_inertia` 为可选有限非负 F32，单位 kg·m²，仅绑骨的 Mode 1、2 球或胶囊可显式携带，含显式零。缺省按零使用，独立读取与转存不得推导。令其为 B，球在质心惯量三轴各加 B，胶囊在刚体局部 XYZ 加 (B,B/4,B)，半高为零也沿用胶囊分支。合成后按有效线性尺度平方缩放一次，不改变质量、中心或形状。

六自由度关节的 `limit_pose` 缺省为 `REST_POSE`。选 `ANIMATION` 须两端绑骨、平移全部锁零，并有显式动画回正或动态 `TARGET_POSE`。设纯动画两端关节标架的相对旋转为 q（A 逆乘 B）。固定时沿用绑定标架，跟随动画或回绑定的驱动目标分别为 q 或单位旋转。随动时以 A 标架右乘 q 作为角限参考，两个目标相应为单位旋转或 q⁻¹。目标切换不改变参考。每次新采样都从纯动画重取 q，平移锚点不动。

角度取 B 端关节标架相对 A 端的旋转。主轴为局部 X。普通姿态分解为 `q = swing × twist`，其中 `swing = [0,y,z,w]` 且 `w ≥ 0`，Pyramid 读数为 `2·atan2(y,w)` 和 `2·atan2(z,w)`。Cone 比较两端主轴夹角。两者的 twist 均按有符号主角度比较，普通纯 twist 的 `±π` 是同一端点。主轴精确反向时，主轴夹角仍为 `π`，twist 与 Pyramid 分量没有唯一读数，求解只保证发布的姿态和速度有限。主轴接近反向的普通姿态仍按作者区间判断。

每个骨只允许一具动态刚体写回。Mode 0 和 Mode 2 必须绑定骨，`NONE` 形状仅用于 Mode 0。Mode 0 的绑定骨和 `immobile_ref_bone` 的自身及祖先均须由纯动画驱动。关节连接两具不同刚体，至少一端动态。`ANIMATION` 回正要求两端均绑定骨。碰撞组为 0–15，非碰撞掩码只使用低 16 位；可选 `non_collision_set` 为 0–65535（缺省或 0 表示未加入同集禁碰组）。任一端掩码中的对应碰撞组位为 1、两端共享相同的非零 `non_collision_set`，或连接两端的关节禁用碰撞，都会屏蔽碰撞。

Mode 2 的父支点资格使用绑定态子骨枢轴检查。先找到最近的绑定刚体的祖先骨。直连该骨上任一刚体的关节，若三轴平移上下限均为零，且锚点到子骨枢轴的距离至多 `0.00001 m`，即提供合格父支点。缺少合格父支点的高级定义仍可使用，raw 编译会按刚体发出告警。

完成步的角限优先级按关节数判断。有骨动态体与最近绑定刚体的祖先骨恰有一条直连关节时，该关节享有唯一父关节的角限保证。无骨 Mode 1 使用直连的 Mode 0 锚，规则相同。重复关节也参与计数。其余关节仍传递限位与弹簧力，冲击、载荷或接触切换时可以短时越界。父支点资格独立判断，Mode 2 在当帧锁点相容时保持根部接缝。

制作服饰互挡时，代理应覆盖可见受压面，并为服饰留出一条保持父支点、角限和片间约束的同侧让行与回位路径。若父支点、父角域与同侧分离在动作中冲突，只有冲突体对可局部重叠，可达邻片仍参与互挡。作品动作的几何可达性独立于 raw 和 M2 的静态安全盒校验。

## Animation 与 controller

动画与控制器的 wire 定义见 [Animation Proto](proto/asset/model/data/animation.proto) 和 [Controller Proto](proto/asset/model/data/animation_controller.proto)。

- 动画名称在文件内唯一；动画长度、关键帧起始时间、混合点以及字面量表达式分量都必须是有限数。
- `blend_weight` 允许缺省，缺省表示没有权重表达式，不得注入通用默认程序。
- 历史格式和 raw 源中的 `start_delay`、`loop_delay` 与 `override_previous_animation` 在当前业务中没有消费方，也不属于当前 Model Schema，转换器会静默丢弃且不产生警告。如果未来需要支持，必须分配新字段并提升 schema version，只对新版本显式携带的值赋予语义，不能让旧的当前容器在运行时升级后突然出现新行为。
- 动画长度与所有 `start_tick` 均以 20 ticks/second 为时间单位。
- 骨骼动画通过骨骼名绑定到几何体，引用应能解析到对应骨骼。Rotation、position 和 scale 分别保存各自轨道，每个分量都是 `ExpressionValue`——即有限 `float` 字面量（`num`）或 `common.Program`（`program.source` 承载 Molang **源字符串**）；`post` 省略时取值等同于 `pre`。
- Loop、easing 与 `oneof` 分支分配以 Proto 定义为准；未知字段和未知枚举按[模型 Schema 的 unstable profile](README.md#normative-proto-快照)处理。
- 指令关键帧（instruction keyframe）在指定 tick 依次执行 `repeated common.Program programs` 的各项。顺序和重复次数具有意义，每项有独立的 `return` 边界。零项不执行程序，旧单值编码读为一项。
- 声音关键帧的 `data` 是合法 UTF-8 的不透明事件选择器，而不是音频或流的外键；它可以是模型声音名、Minecraft 命名空间声音 ID、空值或其他读取方可解释的字符串。同一关键帧序列中的原始顺序可被观察，相同 tick 的记录不得排序或去重。
- Controller 与 state 名称在各自作用域内唯一。`default_state` 为 `optional string`，默认状态与状态转移目标都必须能解析到存在的状态。State 的 `animations` 为 `repeated AnimationReference{ string name = 1; common.Program condition = 2; }`，转移条件为 `common.Program`。`on_entry` 与 `on_exit` 为 `repeated common.Program`，按与指令关键帧相同的单元规则执行。Field 7 未使用，field 8 为 `sound_effects`。

关键帧向量分量的 Bedrock 与 Molang 求值细节、旋转顺序以及 controller 调度尚未冻结为跨渲染器的互操作标准，M2 只证明结构和引用有效。

`common.Program.source` 的字段定义与源码载荷形态不随 Molang 求值语义变化。YSM 在开发期内的语义适用范围由[有界产品例外](../../product-decisions/requirements/req-preserve-model-semantics.md#bcdevelopment-molang-semantics-use-current-contract)限定，具体规则见[静态语言](../../architecture/animation/molang-static-language.md)与[运行设计](../../architecture/animation/molang-runtime.md)。旧表达式的派生编译产物按[内容身份与缓存规则](../../architecture/animation/molang-runtime.md)判为失配并重建，不会把旧生成代码套用到新的源码语义上。

## Common strings、settings 与音频

Common 中的 `strings_blob_id` 引用可解析的 [StringData](proto/asset/strings/StringData.proto)。用户函数名必须非空且唯一，函数体由 `UserFunction.body.source` 承载。Settings 中的所有图像引用均遵循普通 blob 图像规则。配置表单（config form）通过 `read_program.source` 承载读数表达式、通过 `write_program.source` 承载 `<value>=t.value` 形式的写回表达式；选项列表为 `repeated ConfigLabel{ string name = 1; common.Program action_program = 2; }`，其中 `action_program.source` 是该选项的动作表达式；纯动作的单选表单（radio form）以 `"0"` 或 `"return;"` 占位。Label 列表保留声明顺序，下标同时对应显示文本、动作与单选读数，不得按名称重排。如果表单缺少与自身类型匹配的表达式，该交互就不能成为可执行动作。UI metadata 只描述交互表面，Schema 不为未说明字段赋予额外运行时行为。

[Sound Proto](proto/common/sound.proto) 与 Manifest Common 共同定义音频 descriptor，controller 与按钮配置中也可以引用声音名称。普通当前生产者与历史兼容生产者遵循同一音频 profile：

- 声音 `name` 必须是非空且合法的 UTF-8 字符串，在同一 Common 内唯一。多个名称可以共享同一首页和有序块列表，但对媒体的解释必须完全一致。
- `encoding` 只能是精确值 `OGG_OPUS`；`channels` 只允许 1 或 2；`sample_rate` 必须为 48000。`samples` 是应用 pre-skip 和末尾裁剪后单次非循环播放的正 per-channel PCM 帧数，最大为 `9223372036854775807`；Opus 自身的 input-rate hint 不参与解释。
- `first_page` 必须是完整且 CRC 有效的单 packet BOS 页：sequence 为 0、granule 为 0，packet 是 mapping family 0 的 OpusHead，声道数与 descriptor 一致。该页同时固定 pre-skip 与 output gain。
- OpusTags 只保留最小合法骨架以及大小写不敏感的 `R128_TRACK_GAIN` 和 `R128_ALBUM_GAIN`，移除普通注释、封面、ReplayGain 标签和可丢弃的尾部扩展。每种 R128 键至多出现一次，其值是最多 6 个字符、可带前导 `+` 或 `-` 的 ASCII 十进制 `int16`。重复、畸形或越界的 R128 值，以及最低位为 1 的未知尾部扩展，都会使媒体无效。
- `chunk_ids` 必须非空，元素为互不相同的 `1..4294967295` blob ID，排列顺序即 Ogg Opus 流的后续块顺序。每个 ID 必须解析到当前容器中直接存储的 `blob-N`（chunk `encoding` 为空、`decodeSize = 0`、`flags = 0`，hash 覆盖逻辑字节）。每张生成的 Ogg 页不超过 57344 bytes，后续块的大小同样不超过 57344 bytes。首块由完整的 OpusTags 页，加上穿过 pre-skip 直至产生首个有效 PCM 所需的最短完整音频页前缀组成。首块可能因包含多张页而超过普通块上限，但不得附带无关的后续音频。
- 读取方以当前模型声明的 `first_page` 开头，按 `chunk_ids` 的顺序将每个引用的块校验后送入同一解码器。完整字节序列必须构成有限的单逻辑流 Ogg Opus 容器。
- 当前会话按所请求模型判定播放资格。远端缓存可复用同一区域内其他模型或容器留下的已验证字节，每个块都须与当前声明引用的描述符精确匹配。缓存未命中时，以当前请求的模型及其已激活容器的身份联网补取。[精确表示与块复用](manifest-and-identity.md#exact-tuple-与-representation-激活)
- M1 在不读取媒体块的前提下验证 descriptor、首页与块定位结构。Prefix 验证只读取首块并要求生产解码器产出有效输出；M2 完整验证按序逐块送入同一解码器直至通过校验的 EOF，而不必为了验证额外拼接整段音频。运行时按需播放只需拉取该声音自身的块闭包，不要求浏览目录或创建渲染目标时预读全部音频。

未知的 Proto 字段仍按 unstable profile 跳过且不承诺往返保留，不得借此激活未声明的音频能力。Raw 源中无法识别的音频和历史上本就不生效的旧字节按[兼容边界](../../architecture/asset-pipeline/model-compatibility.md)处理，但不会因此放宽对受支持内容的严格校验。

## 分层验证与发布

读取方必须按以下顺序校验，任一步失败即中止（fail closed）：

1. 按 Asset Container 规范校验容器 metadata、版本与 verification。
2. 校验并解析 Manifest 逻辑 payload，检查 schema id、[schema version](README.md#容器绑定) 与 vendor。
3. 检查 `modelHash`、player target、target 唯一性、纹理与命名图像来源声明的不变量，以及 Manifest 中所有 blob 引用的角色相容性。
4. 建立当前请求所需的 blob、声音块、图像、definition 与字符串引用闭包，拒绝 0 值、缺失项、错序复用或类型冲突。
5. 校验各 payload 的存储长度、解码长度、逻辑 hash 与媒体格式；音频还须满足本页的 descriptor 与完整 Ogg profile 约束。
6. 解析 `ModelData`、`StringData`、`GeoModel`、动画与控制器，执行骨骼层级、引用、有限数及[视觉物理](#视觉物理)校验。执行字段保留 `common.Program.source`，字面量分量保留 `ExpressionValue.num`；当前源码 profile 只使用 `format = 0`，不生产也不消费 `Program.bytecode`。M2 不证明源码可执行，源码解析、静态检查与失败归属见[运行时准入](../../architecture/animation/molang-runtime.md)。

通过第 3 步后，即可发布明确标记为 M1 的目录 metadata、model offer 或同步对象，但不能宣称模型完整可用。具体选择或加载请求只能在自身引用闭包通过第 4–6 步后使用，渲染还要求该 target 的 definition、纹理与几何全部通过校验。只有整个模型的全部引用都完成验证，才能声明达到 M2。
