# 模型特效与后处理配置教程（面向创作者）

> [!WARNING]
>
> **快照期提示**
>
> 当前特效配置格式、自定义着色器接口与 `.mxc` 容器尚未冻结，后续版本可能调整字段或效果细节。请保留原始模型与特效源文件备份，并在快照期尽早测试反馈。

## 本文索引

- [1. 启用入口与生效范围](#1-启用入口与生效范围)
- [2. 基础约定与全局限制](#2-基础约定与全局限制)
- [3. 零代码内置特效（推荐入门）](#3-零代码内置特效推荐入门)
  - [贴图泛光（Bloom）](#贴图泛光bloom)
  - [内建镜头演出（Camera FX）](#内建镜头演出camera-fx)
  - [在 effects.json 中配置内置特效](#在-effectsjson-中配置内置特效)
  - [表面特效：边缘光、材质球高光与扫描溶解](#表面特效边缘光材质球高光与扫描溶解)
  - [星芒（star）](#星芒star)
  - [多人描边与轮廓光（contour）](#多人描边与轮廓光contour)
  - [流场折射（distortion）](#流场折射distortion)
- [4. 用 Molang 动态控制特效](#4-用-molang-动态控制特效)
  - [综合示例：动作触发与动态调参](#综合示例动作触发与动态调参)
  - [动作函数与查询函数速查](#动作函数与查询函数速查)
- [5. 自定义着色器（按需进阶）](#5-自定义着色器按需进阶)
  - [effects.json 顶层、纹理槽与自定义参数](#effectsjson-顶层纹理槽与自定义参数)
  - [自定义几何特效（geometry）](#自定义几何特效geometry)
  - [自定义屏幕后处理（screen）](#自定义屏幕后处理screen)
  - [GLSL 编写限制、内置变量与函数速查](#glsl-编写限制内置变量与函数速查)
- [6. 显隐联动、加载机制与客户端开关](#6-显隐联动加载机制与客户端开关)
- [7. 示例模型与调试方式](#7-示例模型与调试方式)
  - [可运行示例](#可运行示例)
  - [常用调试命令](#常用调试命令)
- [8. 常见问题与排查](#8-常见问题与排查)

## 1. 启用入口与生效范围

想使用**边缘光、材质球高光、扫描溶解、星芒、多人描边、流场折射、自定义着色器或骨骼分组**，需要在 `ysm.json` 对应的模型配置下添加 `effects` 字段，指向特效配置文件（通常命名为 `effects.json`，路径从模型根目录算起）：

```json
{
  "spec": 2,
  "files": {
    "player": {
      "model": {
        "main": "models/main.json",
        "arm": "models/arm.json"
      },
      "animation": {
        "main": "animations/main.animation.json"
      },
      "effects": "effects.json",
      "texture": [
        "textures/default.png",
        {
          "uv": "textures/neon.png",
          "emissive": "textures/neon_lights.webp"
        }
      ]
    }
  }
}
```

- **无需 `effects.json` 的用法**：如果只需要**贴图泛光**（`emissive` / `ysm.bone_bloom`）或**内建镜头演出**（`ysm.camera_fx` / `ysm.camera_pulse`），直接配贴图或写动画脚本即可，不必创建 `effects.json`。
- **支持的对象类型**：`files.player`（玩家）、`files.projectiles`（投射物）与 `files.vehicles`（载具）都可以配置 `effects`（下文统称为“目标”）；但**屏幕后处理（`screen`）和内建镜头演出仅支持玩家**，写在投射物或载具上会在导入时报错。没有 `ysm.json` 的旧版纯目录模型不支持 `effects`。
- **生效范围**：
  - 泛光、边缘光、材质球高光、扫描溶解、星芒、多人描边、流场折射与自定义几何特效，均作用于世界中的玩家、投射物与载具本体模型（`main`），联机时其他玩家也能看到（取决于对方客户端设置）。
  - 屏幕后处理与内建镜头演出**只对本地玩家自己生效**（以世界模型为准），即使切到第一人称看不到身体也能触发；内建镜头会覆盖第一人称手部，但保留 HUD 界面。
  - 第一人称手臂、阴影、选模预览、卡片缩略图与背包纸娃娃不单独绘制特效。调试模型外观特效时，请穿上模型并切到世界第三人称。
- **默认开关提醒**：客户端配置 `config/ysm-client.toml` 中 `[effects]` 的 `Enabled` **仅在 `HIGH` 硬件档位默认开启**。开始测试前，先确认总开关和所需分项开关均已开启。
- **重载与查错**：修改文件后，单机执行 `/ysm model reload`（本机模型可用 `/ysmclient model reload`），再执行 `/ysm model errors` 或 `/ysmclient model errors` 查看配置报错。即使客户端关闭特效，模型仍须通过完整导入校验；导出 `.mxc` 后，特效配置、贴图与 Molang 表达式照常生效。

## 2. 基础约定与全局限制

| 项目 | 约定与上限 |
| --- | --- |
| 路径与编码 | `effects.json` 与着色器片段均采用 UTF-8 编码；所有文件路径一律从模型根目录算起 |
| JSON 校验规则 | 禁止重复键，禁止未定义的字段；所有枚举值（如 `mode`、`style`、`route`、`blend` 等）**不区分大小写** |
| 贴图尺寸与格式 | 仅支持静态图（`PNG`、`JPEG`、`WebP`、`AVIF`）；单边 `1..16384`，单张面积 `≤ 16,777,216` 像素（如 `8192×2048`），长边超过 `4096` 会触发扫描告警。详见[模型纹理尺寸](../standards/model-schema/assets-and-validation.md#模型纹理尺寸) |
| 内置特效配额 | 每个目标最多声明 `32` 个星芒点（单画面最多绘制画面内前 `32` 个可见星芒点）；多人轮廓单画面最多容纳 `255` 组有效样式实例 |
| 自定义着色器配额 | 每个目标最多 `32` 个唯一片段（同一文件按同一入口复用只计 1 份），单个片段不超过 `64 KiB`；每个自定义效果最多绑定 `4` 张纹理（槽位 `0..3`），最多 `256` 个参数且参数区总计不超过 `1024` 字节 |
| 屏幕与脉冲配额 | 本地同时最多生效 `4` 个自定义屏幕效果实例；单个实体上 `fx_pulse` 与 `camera_pulse` 共用 `16` 个活跃名额与 `32` 个待处理名额，单次脉冲最长 `600` 秒 |
| 空间与单位 | 自定义着色器中的位置、距离和雾效起止均以**方块（米）**为单位，相对当前相机定位 |

三条最省心的避坑原则：

1. **优先用零代码内置特效**：发光贴图、菲涅尔边缘光、材质球高光、扫描溶解、星芒、多人描边/轮廓光、流场折射和常见镜头特效都已内置，不必手写 GLSL，维护更省心且不占自定义着色器与屏幕名额。
2. **分清“泛光”与“骨骼高亮”**：原有的 `ysmGlow` 骨骼前缀和 `ysm.bone_glow` 只提高模型在游戏里的受光亮度，**不会产生光晕**；想要发光与光晕，请使用发光贴图、`ysm.bone_bloom` 或带泛光参数的特效。
3. **关键动作提示保留普通动画**：玩家可能关闭特效，部分老旧显卡也可能不支持某些绘制能力；重要演出信息应在普通模型动画中保留视觉表现。另外，完整模型加载时就会预备好特效资源，测试短脉冲时直接测第一次触发即可，不必先播一遍预热。

## 3. 零代码内置特效（推荐入门）

不写一行着色器代码，就能为模型制作发光、镜头演出、边缘光、材质球高光、扫描溶解、星芒闪烁、多人描边和玻璃折射。

### 贴图泛光（Bloom）

发光贴图（`emissive`）独立于法线、高光和 PBR 开关，无需 `effects.json`，有两种配法：

- **自动识别配套发光图（推荐）**：普通模型（未写 `origin_ver` 或主版本 `≥ 3`）只需在皮肤同目录下放一张 `<皮肤名>_e.<同扩展名>`，例如给 `skin.png` 配 `skin_e.png`。
- **在 `ysm.json` 中手动指定**：将皮肤条目写成对象 `{"uv": "skin.png", "emissive": "lights.webp"}`。手动写法对旧版 `origin_ver` 也有效，且允许不同文件名或格式；但如果路径写错或图像损坏，模型会直接导入失败。

制作发光贴图的要点：

- **颜色与透明度**：RGB 控制发光颜色与强度（按线性亮度处理），Alpha 控制发光权重；纯黑 `(0, 0, 0)` 或全透明区域不发光。
- **透明底图也能亮**：只要配了发光图，即使基础皮肤对应区域是全透明的，灯带也能单独亮起。
- **修改后重新导出**：已经导出为 `.mxc` 的模型新增发光图后，需要重新导出才会生效。
- **动态开关与调色**：可在动画中调用 `ysm.bone_bloom` 随时调节某根骨骼的泛光亮度、颜色或将其关闭（见第 4 节）。

### 内建镜头演出（Camera FX）

内建镜头特效直接通过动画动作调用，**无需编写 `effects.json`**，只对本地玩家生效，叠加在自定义屏幕后处理之后，覆盖第一人称手部并保留 HUD。

在一次性触发的动作关键帧中写：

```molang
ysm.camera_fx('vignette', 0.25);
ysm.camera_pulse('flash', 0.3, 0.6);
```

- **常驻与脉冲**：`ysm.camera_fx` 设置持续强度（传 `0` 关闭）；`ysm.camera_pulse` 触发按二次缓出逐渐消散的限时脉冲。
- **叠加竞争规则**：8 个通道各自独立计算，在持续强度与所有进行中的脉冲里取**当前有效值最大的一项**；数值相同时，**后触发的生效**。
- **通道顺序**：以下 8 个通道严格按表中从上到下的顺序叠加（通道名**严格区分大小写，一律小写**）：

| 通道名 | 画面效果 | 附加参数 |
| --- | --- | --- |
| `radial_blur` | 以屏幕中心向外的径向动态模糊 | 无 |
| `chromatic_aberration` | 屏幕边缘红蓝分离色差 | 无 |
| `vignette` | 四周压暗暗角 | 无 |
| `focus_lines` | 动漫风格白色边缘速度线 | 无 |
| `desaturate` | 画面去色（变灰） | 无 |
| `invert` | 画面反色 | 无 |
| `tint` | 全屏纯色线性混合（非正片叠底） | 可选 `red, green, blue`（范围 `0..1`，默认白色 `1, 1, 1`） |
| `flash` | 全屏纯白闪光 | 无 |

### 在 effects.json 中配置内置特效

下面的 5 类内置特效（表面预设、星芒、多人轮廓、流场折射）都写在 `effects.json` 的 `effects` 数组中。先了解三条通用规则，后面配置时可以事半功倍：

#### 1. 常驻开关与动作触发

每条效果都需要唯一的 `name`。想要常驻或按条件开启，在与 `name` 同级写 `"active": "1"`（或任意 Molang 条件表达式）；想要只在动作触发时出现，直接省略 `active`，在动画里用 `ysm.fx_pulse('效果名', 时长)` 触发即可。

#### 2. 内置特效的 Molang 参数写法

支持 Molang 的内置参数（例如星芒长度 `length`），都可以按需任选下面三种写法之一：

| 想要的效果 | JSON 写法 |
| --- | --- |
| 固定为 `80` 像素 | `"length": 80` |
| 每次效果启动时算一次，之后保持不变 | `"length": {"default": 80, "startup": "v.star_length"}` |
| 随动画实时伸缩（在 `40..80` 像素之间波动） | `"length": {"dynamic": "60 + 20 * math.sin(ysm.fx_age() * 180)"}` |

- 写成对象时，`startup` 和 `dynamic` 必须二选一；`default` 可以省略（省略时用该参数的内置默认值）。
- 常量和 `default` 必须在参数允许范围内；运行时表达式如果算出无效数值（如 `NaN` 或无穷大），对应分量会自动退回默认值，越界值则限制在合法区间内。
- `color` 等 RGB 颜色参数需要按 `[R, G, B]` 顺序写 3 个表达式字符串；固定某个通道时也要写成字符串，例如 `"color": {"dynamic": ["1.0", "v.green", "v.blue"]}`。

#### 3. 静态隐藏本体表面（`hide_base`）

部分特效（如能量壳、溶解部件、空气热浪）支持设置 `"hide_base": true`。

> [!IMPORTANT]
> **`hide_base` 是模型级的静态设置**：一旦对某根骨骼开启 `"hide_base": true`，它在世界本体、阴影、预览图和身体掩码中都会永久隐藏常规表面——即使效果未触发、玩家关闭了特效或在界面预览，也不会露出占位壳。适合纯特效专用外壳、空气扭曲壳或溶解专用部件，**不要对角色本体必需可见的骨骼使用**。此外，多个效果不能对同一根骨骼同时写出矛盾的 `hide_base`（一边 `true` 一边 `false` 会导入报错）。

### 表面特效：边缘光、材质球高光与扫描溶解

适合在模型表面直接叠加菲涅尔边缘光（`fresnel`）、材质球质感（`matcap`）或科技扫描/消散溶解（`dissolve`）。它们不占自定义着色器或屏幕名额，多人均可见。

下面给出一个动态呼吸边缘光示例（把 `Cabin` 换成自己 `main` 中的骨骼名即可）：

```json
{
  "effects": [
    {
      "name": "rim",
      "active": "1",
      "fresnel": {
        "bones": ["Cabin"],
        "power": 2,
        "color": [0.1, 0.5, 1],
        "intensity": {"dynamic": "0.65 + 0.35 * math.sin(ysm.fx_age() * 120)"},
        "bloom": 0.5
      }
    }
  ]
}
```

#### 三种表面特效对比与参数说明

三者共用静态字段：`bones`（必填，`main` 骨骼名数组）、`cull_mode`（可选，默认 `AUTO`）、`hide_base`（可选，见下方限制）。其余动态参数均支持[内置 Molang 写法](#在-effectsjson-中配置内置特效)，括号内为默认值与范围（`color` 均默认白色 `[1, 1, 1]`、各分量 `0..1`；`intensity` 默认 `1`、`bloom` 默认 `0`，范围均为 `0..4`）：

| 类型 | 效果与贴图要求 | `hide_base` 要求 | 支持 Molang 的参数（按求值顺序） |
| --- | --- | --- | --- |
| `fresnel`（菲涅尔边缘光） | 视线越贴近模型边缘越亮。贴在常规模型上时会沿用皮肤贴图的透明镂空；另建能量壳时可开 `hide_base: true`，不依赖皮肤贴图 | 普通骨与 `hide_base` 壳均可 | `power`（`3`，`0.25..16`，越大越收束在边缘）、`color`、`intensity`、`bloom` |
| `matcap`（材质球高光） | 必填 `matcap_texture_key`（引用顶层 `textures` 的球面高光图）。正对镜头取图中心，朝右取右边，朝上取上方；用贴图 Alpha 控制强度，透明区域无高光 | **仅限普通骨**（不可 `hide_base: true`） | `intensity` |
| `dissolve`（扫描与溶解） | 必填 `noise_texture_key`（引用顶层 `textures` 的噪声图，按模型 UV 平铺读取红通道）。可选 `mode`：`SCAN`（默认，仅在表面扫过亮边）或 `DISSOLVE`（按噪声逐块消失并保留燃烧亮边） | `SCAN` **仅限普通骨**；`DISSOLVE` **必须** `hide_base: true` | `progress`（`0`，`0..1`）、`edge_width`（`0.08`，`0..1`，`0` 关亮边）、`color`、`intensity`（仅调亮边）、`bloom` |

实用提醒：

- **硬边方块与边缘光**：`fresnel` 依据每个面的法线朝向计算，平直的大方块可能出现整面同时发亮；想要柔和的弧面过渡，可在建模时适度细分曲度。
- **混写普通骨与专用壳**：如果同一条 `fresnel` 里混填了普通骨和 `hide_base` 外壳，两者会同生共死（皮肤缺失或泛光受限时一起降级或跳过）。希望壳在任何情况下都能独立显示时，拆成两条效果即可。
- **扫描 vs 真溶解**：`dissolve` 默认是 `SCAN`（只在原皮肤上扫过光带，不隐藏本体）；想让部件真正从无到有或彻底消散，请为该部件建专用骨骼、设 `"mode": "DISSOLVE"` 并配合 `"hide_base": true`。`progress` 从 `0` 走到 `1` 时，噪声值低于进度的区域先消失，亮边停留在未消失一侧；在 `0` 和 `1` 两端不会残留亮边。
- **关闭泛光仍可见**：即使玩家关闭了 Bloom，表面特效的本体颜色依然正常显示。

### 星芒（star）

在剑尖、灯头、宝石或饰品高光处生成随骨骼移动的十字或单轴闪光，支持旋转与泛光，其他玩家也能看到。

做法是在 `main` 中放一根空定位骨把枢轴（pivot）摆到亮点位置（或直接借用现有骨骼配合 `offset` 偏移）：

```json
{
  "effects": [
    {
      "name": "antenna",
      "active": "1",
      "star": {
        "points": [{"bone": "Tip"}],
        "length": 24,
        "rotation": {"dynamic": "45 * ysm.fx_age()"},
        "color": [0.45, 0.85, 1],
        "bloom": 0.7
      }
    }
  ]
}
```

#### 字段说明

静态字段：

- `points`（必填，至少 1 个）：亮点列表，每项必填 `bone`，可选 `offset: [x, y, z]`（单位为**模型像素**，沿建模编辑器轴向从骨骼枢轴偏移，例如 `[0, 8, 0]` 表示上移 8 个模型像素）。同一条效果内的所有点共用样式，也可多次引用同一根骨骼。
- `shape`（可选，默认 `CROSS`）：`CROSS` 为十字四向星芒，`HORIZONTAL` 为单轴双向拉丝光刺，两者都支持旋转。

动态参数（均支持 Molang，按表中顺序求值）：

| 参数 | 默认值 | 说明与范围 |
| --- | --- | --- |
| `length` | `60` | 中心到单侧尖端的长度（`0..128` 屏幕像素，支持小数） |
| `width` | `1` | 光刺宽度（`0..8` 屏幕像素，支持小数） |
| `rotation` | `0` | 旋转角度（任意度数；屏幕向右为 `0°`，顺时针为正，负值逆时针） |
| `color` | `[1, 1, 1]` | RGB 颜色（各分量 `0..1`） |
| `intensity` | `1` | 星芒亮度（`0..4`） |
| `bloom` | `0` | 泛光强度（`0..4`；关闭泛光时仍保留星芒本体） |

使用要点与限制：

- **把亮点放在模型表面外侧**：模型自身也会挡住亮点。一旦中心点被方块或模型自身挡住，整颗星芒会直接隐藏；如果只是光刺末端碰到前景物体，则只截断被挡住的部分。
- **名额上限**：每个目标合计最多声明 `32` 个点。叠加多个脉冲时，单画面按声明、实例与点序最多绘制画面内可见且有亮度（尺寸、强度非零且颜色非纯黑）的前 `32` 个点；之后再判断方块遮挡，被挡住的点不会把名额让给后面的点。
- **骨骼显隐联动**：绑定骨隐藏、祖先隐藏或骨骼透明度为 `0` 时，对应星芒同步消失。缺少可靠世界深度时星芒会自动跳过。
- 想看单轴挥臂闪光的完整动画配合，可参考示例 [star.json](effects/star.json) 中的 `flash` 项。

### 多人描边与轮廓光（contour）

基于骨骼分组（`bone_groups`）在角色或载具轮廓上绘制硬边描边、柔和外光晕或内侧逆光轮廓线。与普通反转法线描边不同，它不会在方块硬边或纸片薄片上裂角，且**所有玩家都能看到**（取决于各自客户端开关）。

下面示例给挥臂加橙色外光晕，其余部位统一加黑色硬边描边：

```json
{
  "bone_groups": { "Signal": 2 },
  "effects": [
    {
      "name": "arm",
      "active": "1",
      "contour": {
        "groups": [2],
        "style": "AURA",
        "color": [1, 0.55, 0.12]
      }
    },
    {
      "name": "ink",
      "active": "1",
      "contour": {
        "color": [0, 0, 0]
      }
    }
  ]
}
```

#### 样式与字段说明

静态字段：`style`（可选，默认 `OUTLINE`）、`groups`（可选，互不重复的 `1..255` 整数数组，**省略表示选中所有常规分组**，填 `[]` 无效）。动态参数支持 Molang（按求值顺序）：`color`（默认 `[1, 1, 1]`，分量 `0..1`）、`opacity`（默认 `1`，范围 `0..1`），仅 `RIM` 额外支持 `direction`：

| `style` | 画面效果 | 支持 Molang 的参数 |
| --- | --- | --- |
| `OUTLINE`（默认） | 轮廓外侧 `2` 像素硬边描边（黑色也能正常压暗背景） | `color`、`opacity` |
| `AURA` | 轮廓外侧 `4` 像素柔和光晕，向外自然淡出 | `color`、`opacity` |
| `RIM` | 轮廓内侧 `3` 像素迎光亮边，宽度固定，只沿边缘迎光一侧提亮（模型内部的普通表面转折不会单独画线） | `color`、`opacity`、`direction`（从模型指向光源的角度，默认 `-135°` 即左上；向右为 `0°`，顺时针为正） |

使用要点与限制：

- **顺序决定优先级**：同一角色、同一分组只会应用**排在最前面的那条有效规则**（同条效果下常驻优先于脉冲，脉冲按触发先后排序）。例如上面的示例，如果把全选黑边 `ink` 写到 `arm` 前面，黑边会先占走所有分组，橙色光晕就不会显示。
- **不占名额的情况**：`opacity` 为 `0`，或 `RIM` 颜色设为纯黑时，不会占用该分组的轮廓名额，后面的规则依然可以生效。
- **参与范围与数量上限**：贴图透明镂空区域和 `hide_base: true` 部件不参与轮廓；同一角色不同部位之间如果选到相同样式，接缝处不会画出多余内线；单个画面最多容纳 `255` 组有效轮廓样式。不同模型可以自由复用相同组号，互不干扰。
- **遮挡与光影边界**：多人轮廓不参与 Bloom 泛光，且会自动检测方块遮挡（隔墙看不到被挡住的轮廓；缺少可靠深度时跳过）。部分不写深度的半透明方块可能挡不住轮廓；细栏杆能挡住自己那一小条，但旁边几像素的背景可能仍会染边；开光影包时，抗锯齿抖动（TAA）或水下画面扭曲也可能导致边缘轻微错位。另外，自定义屏幕后处理读到的仍是本地玩家自己的分组掩码。

### 流场折射（distortion）

通过一张流场数据图扭曲模型背后的场景画面，适合玻璃、水晶、护盾或热浪空气波动：

```json
{
  "textures": {
    "flow": "textures/flow.png"
  },
  "effects": [
    {
      "name": "glass_refract",
      "active": "1",
      "distortion": {
        "bones": ["Glass"],
        "flow_texture_key": "flow",
        "effect_scale": 3.0,
        "cull_mode": "AUTO",
        "hide_base": false
      }
    }
  ]
}
```

#### 流场图绘制规则

- **按原始数值读取**：流场图是数据图，不做色彩空间转换。
- **R / G 通道（偏移方向）**：以 **`128` 为零偏移**，`0` 为 `-1`（向左/向下），`255` 为 `+1`（向右/向上）。静止不扭曲的区域涂成 `(128, 128, 0, 255)`，或直接把 Alpha 涂成 `0` 即可。
- **B 通道**：不使用。
- **A 通道（遮罩与强度）**：同时决定覆盖率与扭曲幅度，Alpha 为 `0` 时完全不扭曲。
- **像素偏移估算**：远离屏幕边缘时，实际偏移像素 ≈ 方向 × A × `effect_scale` × 骨骼折射倍率。例如像素 `(255, 128, 0, 255)` 配合 `effect_scale: 3` 和 `ysm.bone_distortion('Glass', 2)`，大约向右偏移采样 `6` 像素。
- **边界行为**：所有折射都基于特效开始前的同一张背景画面计算，不会多层反复折射；靠近屏幕边缘（约 4% 宽度内）会自动平滑减弱，避免边缘拉伸穿帮。

#### `distortion` 字段说明

`distortion` 内部字段均为静态常量；要动态开关整条效果请用外层 `active`，要动态调节折射幅度请配合动画函数 `ysm.bone_distortion`：

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `bones` | 是 | — | 参与折射的 `main` 骨骼名数组（至少 1 根） |
| `flow_texture_key` | 是 | — | 顶层 `textures` 中声明的流场贴图键名 |
| `effect_scale` | 是 | — | 基础折射像素幅度（非负常量；设为 `0` 会跳过该效果，需动态调节时请填正数） |
| `cull_mode` | 否 | `AUTO` | 面剔除：`AUTO`（沿用模型各面原设置）、`BACK`、`FRONT`、`NONE`（双面） |
| `hide_base` | 否 | `false` | 设为 `true` 时静态隐藏常规表面，仅保留空气扭曲（规则见上文 `hide_base` 提示） |

## 4. 用 Molang 动态控制特效

除了给每条效果写常驻开关 `"active": "v.enabled > 0"`，还可以在动画指令关键帧、状态机进退回调（`on_entry` / `on_exit`）或轮盘按钮动作中，实时调节骨骼泛光、折射强度、镜头通道，或触发限时特效脉冲。

### 综合示例：动作触发与动态调参

下面示例省略了 `shockwave` 的 `active` 字段，只在动作触发时播放，并把冲击强度作为附加参数传给效果：

1. 在动画时间轴或动作回调中触发：

```molang
ysm.bone_bloom('Emitter', 2.0, 1.0, 0.5, 0.2);
ysm.bone_distortion('Glass', 1.8);
ysm.fx_pulse('shockwave', 1.2, 0.85);
```

2. 在 `effects.json` 中读取脉冲进度与附加参数：

```json
{
  "effects": [
    {
      "name": "shockwave",
      "screen": {
        "composite": "shaders/shockwave.frag",
        "parameters": [
          {
            "name": "power",
            "type": "FLOAT",
            "default": 0.0,
            "startup": "ysm.fx_arg(0)"
          },
          {
            "name": "fade",
            "type": "FLOAT",
            "default": 1.0,
            "dynamic": "1.0 - ysm.fx_progress()"
          }
        ]
      }
    }
  ]
}
```

- **启动参数 vs 动态参数**：`startup` 在实例刚启动时计算一次（适合锁住触发瞬间的数值）；`dynamic` 随动画每轮更新（适合追踪运行时间、进度或角色状态）。
- **常驻与脉冲互不冲突**：同一条效果可以既带 `active` 又被 `ysm.fx_pulse` 触发，多次触发同名脉冲也会各自生成独立实例，互不覆盖。

### 动作函数与查询函数速查

#### 1. 动作控制函数（仅动作位置可用）

以下 5 个函数属于动作型（`ACTION`），只能在动画指令关键帧、状态机 `on_entry`/`on_exit`、轮盘按钮动作等位置调用，不能写在骨骼关键帧、条件表达式或 `effects.json` 中：

| 函数签名 | 适用目标 | 参数范围与效果说明 |
| --- | --- | --- |
| `ysm.bone_bloom(name, intensity[, r=1, g=1, b=1])` | 玩家、投射物、载具 | 设置指定骨骼的泛光倍率与 RGB 染色（均为 `≥ 0` 的浮点倍率，默认 `1, 1, 1`，**不是** `0..255`；参数非法时整次调用忽略）。持续生效直到重写，**不继承给子骨**。传 `0` 会连同发光贴图一起关闭；模型无发光图时自动改用基础皮肤并叠加骨骼染色 |
| `ysm.bone_distortion(name, strength)` | 玩家、投射物、载具 | 设置指定骨骼的折射倍率（`≥ 0`，默认 `1.0`，`0` 关闭）。仅对声明在 `distortion.bones` 中的骨骼有效，持续生效，**不继承给子骨** |
| `ysm.camera_fx(channel, intensity[, r=1, g=1, b=1])` | 仅本地玩家 | 设置指定通道的持续镜头效果（`intensity ≥ 0`，传 `0` 清除；RGB 仅 `tint` 使用并限制在 `0..1`） |
| `ysm.camera_pulse(channel, duration, intensity[, r=1, g=1, b=1])` | 仅本地玩家 | 触发限时镜头脉冲（`duration > 0`，上限 `600` 秒；`intensity > 0`；RGB 仅 `tint` 使用并限制在 `0..1`） |
| `ysm.fx_pulse(name, duration[, a=0, b=0, c=0, d=0])` | 对应效果所在目标 | 触发 `effects.json` 中同名效果的限时实例（`duration > 0`，上限 `600` 秒）；最多附带 4 个浮点参数，缺省为 `0` |

#### 2. 实例状态查询函数（仅效果参数表达式可用）

以下 4 个函数在 `effects.json` 参数的 `startup` / `dynamic` 表达式中返回当前实例的状态；在 `active` 条件或其他位置调用一律返回 `0`：

| 函数签名 | 返回值 |
| --- | --- |
| `ysm.fx_age()` | 当前实例已运行秒数；常驻条件首次成立时从 `0` 开始计时，条件断开再重新成立后会归零重计 |
| `ysm.fx_duration()` | 脉冲总时长秒数（常驻实例返回 `0`） |
| `ysm.fx_progress()` | 脉冲进度 `0..1`（常驻实例返回 `0`） |
| `ysm.fx_arg(index)` | 读取 `ysm.fx_pulse` 传入的第 `index` 个附加参数（`0..3`，越界或常驻实例返回 `0`） |

> [!IMPORTANT]
> **脉冲名额与表达式边界**
>
> - **不要每帧刷脉冲**：单个实体的 `ysm.fx_pulse` 与 `ysm.camera_pulse` 共用 **16 个活跃**与 **32 个待处理**名额；把脉冲写进每帧循环更新会很快占满名额，导致后续触发被丢弃。
> - **不要在特效表达式里驱动主动画逻辑**：动画更新时先判断已启用效果的 `active`，新实例先算一次 `startup` 再算 `dynamic`，运行中的实例只更新 `dynamic`；即使效果暂时没画出来或屏幕名额已满，实例仍可能继续计时，而玩家关闭特效开关后实例会立刻终止。请不要把影响角色动作或换装的关键变量写入放在特效表达式里。
> - **游戏暂停时计时冻结**：单机暂停期间，所有脉冲进度与 `ysm.fx_age()` 都会停在当前时刻，恢复游戏后继续播完。

## 5. 自定义着色器（按需进阶）

当第 3 节的零代码内置特效无法满足定制需求时（例如带地面交界发光带的能量护盾、顶点变形、主体景深柔焦、条带 LUT 调色或全屏冲击波），可以在 `effects.json` 中编写自定义几何特效（`geometry`）或自定义屏幕后处理（`screen`）。

### effects.json 顶层、纹理槽与自定义参数

#### 顶层字段

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `textures` | 否 | 贴图字典 `{"键名": "相对路径"}`，键名不可为空，供内置预设、折射与自定义纹理槽引用，独立于模型皮肤 |
| `bone_groups` | 否 | 骨骼分组字典 `{"骨骼名": 组号}`，骨骼必须在 `main` 中存在，组号限 `1..255`。未指定时普通骨默认 `1`，`hide_base` 骨默认 `0`；可单独声明，不必搭配自定义着色器 |
| `effects` | 否 | 效果定义列表，按声明顺序调度。每项必填唯一非空 `name`、可选 `active`，并在 `fresnel` / `matcap` / `dissolve` / `star` / `contour` / `distortion` / `geometry` / `screen` 中选一种主体 |

#### 自定义纹理槽（`textures` 数组）

每个 `geometry` 或 `screen` 效果最多绑定 `4` 张自定义纹理，以下 **5 个字段全部必填**：

```json
"textures": [
  {
    "slot": 0,
    "key": "noise",
    "wrap": "REPEAT",
    "filter": "LINEAR",
    "color_space": "DATA"
  }
]
```

| 字段 | 可选值与说明 |
| --- | --- |
| `slot` | 槽位编号 `0..3`，同一效果内不可重复，在 GLSL 中对应 `ysm_sample_tex0`..`ysm_sample_tex3` |
| `key` | 顶层 `textures` 中声明的键名 |
| `wrap` | `REPEAT`（平铺重复）或 `CLAMP`（边缘拉伸，不重复） |
| `filter` | `LINEAR`（平滑线性过滤）或 `NEAREST`（像素临近采样） |
| `color_space` | `COLOR`（色彩图，采样时自动转线性空间）或 `DATA`（噪声、遮罩、LUT、流场等数据图，按原始值读取；**几何顶点阶段仅允许使用 `DATA`**） |

#### 自定义参数（`parameters` 数组）

```json
"parameters": [
  { "name": "tint_color", "type": "VEC3", "default": [0.2, 0.8, 1.0] },
  { "name": "opacity", "type": "FLOAT", "default": 0.5, "dynamic": "v.shield_alpha" },
  { "name": "offset_xy", "type": "VEC2", "default": [0.0, 0.0], "startup": ["ysm.fx_arg(0)", "ysm.fx_arg(1)"] }
]
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `name` | 是 | 效果内唯一的 GLSL 标识符；**禁止**以 `u_`、`ysm_`、`gl_`、`GL_` 开头，不可与 GLSL 关键字、`main` 或内置输入名重名。在 GLSL 中直接按 `name` 使用 |
| `type` | 是 | `FLOAT`、`VEC2`、`VEC3`、`VEC4`、`INT`、`BOOL` |
| `default` | 否 | 默认值（须与类型和分量数一致；省略时为 `0` / `0.0` / `false`）。运行时算出无效数值会自动退回此值 |
| `startup` / `dynamic` | 否 | 二选一，都不写则为常量。标量写单个 Molang 字符串，向量写长度一致的表达式数组（每分量一条） |

> [!TIP]
> **参数容量建议**：单个效果最多 `256` 个参数，参数区上限 `1024` 字节（大致相当于 `64` 个 `vec4`）。参数较多时，把单个 `float`/`int`/`bool` 紧跟在 `vec3` 后面，或把标量连续放在一起，能更省空间。

### 自定义几何特效（geometry）

使用选定骨骼的网格额外绘制一层表面叠加、发光层，或双通道同时输出。

#### 最小可用示例

`effects.json` 片段：

```json
{
  "effects": [
    {
      "name": "energy_veil",
      "active": "1",
      "geometry": {
        "bones": ["Veil"],
        "route": "OVERLAY_AND_EMISSION",
        "blend": "WEIGHTED_OIT",
        "fragment": "shaders/veil.frag"
      }
    }
  ]
}
```

`shaders/veil.frag`：

```glsl
void ysm_fragment(out vec4 surface, out vec3 glow) {
    surface = vec4(1.0, 0.25, 0.05, 0.3);
    glow = vec3(0.4, 0.08, 0.02);
}
```

#### `geometry` 字段说明

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `bones` | 是 | — | 参与绘制的 `main` 骨骼名数组（至少 1 根） |
| `route` | 是 | — | 输出通道：`OVERLAY`（仅表面叠加）、`EMISSION`（仅发光）、`OVERLAY_AND_EMISSION`（双路输出） |
| `blend` | 否 | `ALPHA` | 混合模式（见下表）；**`EMISSION` 通道禁止使用 `WEIGHTED_OIT`** |
| `cull_mode` | 否 | `AUTO` | 面剔除：`AUTO`（沿用模型各面原设置）、`BACK`、`FRONT`、`NONE`（双面） |
| `hide_base` | 否 | `false` | 是否静态隐藏这些骨骼的常规表面（规则同上文 `hide_base`） |
| `uses_scene_color` | 否 | `false` | 需在片元中调用 `ysm_sample_scene` / `ysm_scene_size` 时设为 `true` |
| `uses_depth` | 否 | `false` | 需在片元中读取场景深度或使用 `ysm_depth_fade` 时设为 `true` |
| `vertex` | 否 | 无 | 可选顶点位移片段路径（省略即不做顶点位移） |
| `fragment` | 是 | — | 必填片元着色器片段路径 |
| `textures` / `parameters` | 否 | `[]` | 自定义纹理槽与参数声明 |

#### 混合模式（`blend`）选型

| 模式 | 颜色输入约定 | 适用场景与注意 |
| --- | --- | --- |
| `ALPHA` | 常规 RGBA（RGB 未预先乘以 Alpha） | 普通半透明叠加；多层交叉时先后顺序取决于绘制次序 |
| `ADDITIVE` | 常规 RGBA（按 `rgb * a` 叠加提亮） | 光刃、光束、能量线等提亮特效 |
| `PREMULTIPLIED` | 预乘 RGBA（`rgb` 已预先乘过 `a`） | 同时需要自发光与局部遮挡的柔边特效 |
| `REPLACE_REFRACT` | 常规 RGBA（`a` 控制替换覆盖率） | 配合 `uses_scene_color: true` 扭曲背景色后按覆盖率替换原画面 |
| `WEIGHTED_OIT` | 常规 RGBA | 适合互相穿插的多层薄纱、法阵与半透明护盾；近距离高不透明层仍会轻微串色，且无法把普通头发或水面插回特效层间。客户端关闭加权透明时自动退回 `ALPHA` 直画 |

#### 几何阶段入口函数与输出规则

| 阶段 / 通道 | 必须实现的入口签名 | 说明 |
| --- | --- | --- |
| 顶点（`vertex`，可选） | `vec3 ysm_vertex_offset(vec3 modelPos, vec3 camRelPos, vec3 worldNormal, vec2 uv)` | 返回相对相机的世界空间位移向量（单位方块）。不可修改 UV、法线，也不能读取顶点色或组号 |
| 片元 `OVERLAY` | `void ysm_fragment(out vec4 c)` | 输出叠加色 `c`（也可复用双参函数，发光输出会被忽略） |
| 片元 `EMISSION` | `void ysm_fragment(out vec3 e)` | 输出线性发光强度 `e`（也可复用双参函数，叠加输出会被忽略） |
| 片元 `OVERLAY_AND_EMISSION` | `void ysm_fragment(out vec4 c, out vec3 e)` | 同时输出叠加色与线性发光强度 |

- **发光不受 Alpha 影响**：双路输出时，发光 `e` **不乘以**叠加 Alpha `c.a`；即使 `c.a = 0`，`e` 依然会发光。要同时丢弃两路像素，直接调用 `discard;`。
- **自动保护与雾效**：输出中的无效数值（`NaN`/`Inf`）会自动归零；发光强度限制在 `[0, 64]` 内，并自动乘以地形雾衰减。

### 自定义屏幕后处理（screen）

仅对**本地玩家**生效，可用于全屏调色、景深柔焦、轮廓突出或冲击波等镜头演出。

#### 最小可用示例

`effects.json` 片段（两张半分辨率临时图分离模糊 + 主合成）：

```json
{
  "bone_groups": { "Head": 7, "Body": 7 },
  "effects": [
    {
      "name": "soft_focus",
      "active": "1",
      "screen": {
        "uses_player_mask": true,
        "temp": "shaders/blur_h.frag",
        "resolution": "HALF",
        "temp2": "shaders/blur_v.frag",
        "composite": "shaders/focus.frag"
      }
    }
  ]
}
```

单遍主合成示例（将画面绿色降至 80%）：

```glsl
vec4 ysm_composite(vec2 uv) {
    vec4 scene = ysm_sample_scene(uv);
    return vec4(scene.rgb * vec3(1.0, 0.8, 1.0), 1.0);
}
```

#### `screen` 字段说明

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `uses_depth` | 否 | `false` | 需读取场景深度时设为 `true`。开启后会在**普通第一人称手部之前**执行，未开启则在手部之后执行 |
| `uses_player_mask` | 否 | `false` | 需用 `ysm_sample_player_mask` / `ysm_fetch_player_mask` 识别本地玩家身体区域时设为 `true` |
| `temp` | 否 | 无 | 可选第一张临时图片段路径 |
| `resolution` | 否 | 单图时 `FULL` | 第一张临时图分辨率：`FULL`、`HALF` 或 `QUARTER`（仅配置了 `temp` 时允许） |
| `temp2` | 否 | 无 | 可选第二张临时图片段路径（必须同时配置 `temp`） |
| `resolution2` | 否 | 沿用 `resolution` | 第二张临时图分辨率（仅配置了 `temp2` 时允许） |
| `composite` | 是 | — | 必填全尺寸主合成片段路径 |
| `textures` / `parameters` | 否 | `[]` | 自定义纹理槽与参数声明 |

#### 屏幕阶段入口函数与多遍限制

| 阶段 | 必须实现的入口签名 | 读写权限与输出说明 |
| --- | --- | --- |
| `temp` | `vec4 ysm_temp_pass(vec2 uv)` | 可读取本效果开始前的场景画面与已声明输入；输出高精度浮点 RGBA（可保留负值、大于 `1` 的值与自定义 Alpha） |
| `temp2` | `vec4 ysm_temp_pass(vec2 uv)` | 在 `temp` 基础上额外可读 `ysm_sample_temp` / `ysm_temp_size`；输出同上 |
| `composite` | `vec4 ysm_composite(vec2 uv)` | 全尺寸写回主画面，额外可读 `ysm_sample_temp2` / `ysm_temp2_size`；返回值 Alpha 被忽略（固定按 `1.0` 处理） |

- **双临时图分辨率限制**：同时配置 `temp` 与 `temp2` 时，`resolution` 和 `resolution2` **都只能选 `HALF` 或 `QUARTER`，不能选 `FULL`**。缩小尺寸按原分辨率除以 `2` 或 `4` 向上取整。
- **临时图仅限单次内部传递**：`temp` 与 `temp2` 仅供当前效果在本帧的后续步骤读取，下一个效果或下一帧无法读取；每个屏幕效果读到的 `ysm_sample_scene` 都是轮到自己时的画面。
- **同时生效上限**：本地同时最多运行 **4 个**自定义屏幕实例，按 `effects` 声明顺序分配（同一声明下常驻实例优先于脉冲，脉冲按触发先后排序）。内建镜头特效不占这 4 个名额。
- **禁止 `discard`**：屏幕片段必须为每个像素输出完整颜色，不能使用 `discard`。

### GLSL 编写限制、内置变量与函数速查

#### 1. 语法限制

自定义片段基于 **GLSL 410 Core**，只需编写入口函数和辅助函数，文件头与资源声明由引擎自动补齐：

- **禁止书写**：`#version`、`#extension`、`#pragma`、`#line`、`#include`；顶层 `in` / `out` / `uniform` / `attribute` / `varying` / `layout` / `subroutine`；`main()`；直接读写 `gl_Position`、`gl_FragDepth`、`gl_ClipDistance`、`gl_SampleMask`、`gl_PointSize`；自定义与引擎同名的 `ysm_*` 函数；修改只读输入 `v_worldNormal`。
- **允许书写**：局部辅助函数、常量，以及常规 `#define` / `#if` / `#ifdef` 条件编译（宏名不得覆盖 `u_*`、内置 `ysm_*`、`v_*` 或自定义参数名，且禁用 `GL_*`、`__LINE__`、`__VERSION__`、`__FILE__`）。
- **按引用位置独立校验**：同一份代码可以被多个效果复用，但每个引用位置会按实际权限单独检查——比如未声明 `uses_depth: true` 就调用 `ysm_sample_depth` 会直接报错，报错行号对应你的源文件行号。

#### 2. 全局只读变量（所有自定义阶段通用）

| 变量名 | 类型 | 含义与单位 |
| --- | --- | --- |
| `u_time` | `float` | 特效时钟（秒，随世界更新推进，暂停时不走） |
| `u_fxAge` / `u_fxDuration` / `u_fxProgress` | `float` | 实例已运行秒数 / 脉冲总时长秒数 / 脉冲进度 `0..1`（常驻实例后两项为 `0.0`） |
| `u_fxArgs` | `vec4` | `ysm.fx_pulse` 传入的 4 个附加参数 `(a, b, c, d)`（常驻实例全 `0.0`） |
| `u_viewportSize` / `u_invViewportSize` | `vec2` | **当前输出画面**的像素宽高与单像素 UV 跨度（在半/四分之一临时图中为缩小后的尺寸） |
| `u_nearFar` | `vec2` | 相机近/远裁剪面距离 `(near, far)`（方块） |
| `u_cameraForward` | `vec3` | 相机朝向单位向量（世界空间） |
| `u_entityRelPos` / `u_startupRelPos` | `vec3` | 当前实体位置 / 实例启动瞬间实体位置相对相机的偏移（方块），常驻与脉冲均有效 |
| `u_fogColor` / `u_fogStartEnd` | `vec4` / `vec2` | 当前地形雾 RGBA 颜色与起止距离（方块；无雾时全 `0`） |
| `u_view` / `u_invView` / `u_proj` / `u_invProj` / `u_viewProj` / `u_invViewProj` | `mat4` | 相机相对世界空间、视图空间与裁剪空间之间的变换矩阵及逆矩阵 |
| `u_pipelineFlags` | `uint` | 状态位：`1u` = 光影包开启；`2u` = 第一人称无身体；`4u` = 当前阶段深度可用 |

#### 3. 几何片元专属只读输入

仅在几何片元阶段可用（顶点与屏幕阶段不可访问）：

| 变量名 | 类型 | 含义 |
| --- | --- | --- |
| `v_uv` | `vec2` | 贴图 UV 坐标 |
| `v_modelPos` | `vec3` | 骨骼变换后、顶点位移前的模型空间位置（方块） |
| `v_camRelPos` | `vec3` | 顶点位移后的相机相对世界空间位置（方块） |
| `v_worldNormal` | `vec3` | 单位世界空间面法线（只读，不可写入） |
| `v_color` | `vec4` | 顶点色（含骨骼染色，范围 `0..1`） |
| `v_vertexOffset` | `vec3` | `ysm_vertex_offset` 返回的实际位移向量（无顶点片段时为 `0`） |
| `v_groupId` | `flat uint` | 骨骼组号（`0..255`） |

#### 4. 内置采样与辅助函数速查

| 函数签名 | 可用阶段 | 前置条件 | 作用 |
| --- | --- | --- | --- |
| `vec4 ysm_sample_tex0(vec2 uv)` .. `ysm_sample_tex3(vec2 uv)` | 几何顶点、几何片元、屏幕各遍 | 声明对应 `slot`（`0..3`）；顶点阶段仅限 `color_space: "DATA"` | 采样自定义纹理槽 |
| `vec4 ysm_sample_base(vec2 uv)` | 仅几何片元 | 无 | 采样模型基础皮肤贴图 |
| `vec4 ysm_sample_scene(vec2 uv)` / `vec2 ysm_scene_size()` | 几何片元、屏幕各遍 | 几何片元需 `uses_scene_color: true`；屏幕默认可用 | 采样场景画面 / 查询场景像素宽高 |
| `float ysm_sample_depth(vec2 uv)` | 几何片元、屏幕各遍 | `uses_depth: true` | 采样原始深度值 `[0, 1]` |
| `float ysm_linear_depth(float rawDepth)` | 几何片元、屏幕各遍 | `uses_depth: true` | 将原始深度值换算为离相机的前向距离（方块） |
| `vec3 ysm_reconstruct_cam_rel_pos(vec2 uv, float rawDepth)` | 几何片元、屏幕各遍 | `uses_depth: true` | 按屏幕 UV 与深度反算相对相机的世界坐标（方块） |
| `float ysm_camera_fade(float nearDist, float farDist)` | 仅几何片元 | 无 | 离相机前向距离在 `[nearDist, farDist]` 内平滑淡入 `0..1`，适合靠近镜头时柔和淡出 |
| `float ysm_depth_fade(float fadeDistance)` | 仅几何片元 | `uses_depth: true` | 背后场景与当前表面的前向间距在 `0..fadeDistance`（方块）内返回 `0..1`，适合护盾接触亮带与软边交界 |
| `vec4 ysm_sample_temp(vec2 uv)` / `vec2 ysm_temp_size()` | 仅屏幕 `temp2`、`composite` | 已声明 `temp` | 采样第一张临时图 / 查询其像素宽高 |
| `vec4 ysm_sample_temp2(vec2 uv)` / `vec2 ysm_temp2_size()` | 仅屏幕 `composite` | 已声明 `temp` 与 `temp2` | 采样第二张临时图 / 查询其像素宽高 |
| `uint ysm_sample_player_mask(vec2 uv)` / `uint ysm_fetch_player_mask(ivec2 px)` | 仅屏幕各遍 | `uses_player_mask: true` | 按 UV 或像素坐标读取本地玩家身体组号 `0u..255u`（背景、无身体第一人称、手部与 `hide_base` 骨均返回 `0u`） |

## 6. 显隐联动、加载机制与客户端开关

### 换装隐藏、缩放与换肤联动

- **骨骼隐藏与零缩放**：骨骼自身隐藏、祖先隐藏整支子树，或本骨及任一祖先任一轴缩放为 `0` 时，该骨上的泛光、表面预设、星芒、折射与自定义几何特效都会自动跳过。
- **透明度联动**：用 `ysm.bone_transparency(name, 0)` 将骨骼设为完全透明时，内置泛光、星芒与折射也会同步跳过。
- **换皮肤保留状态**：同一模型切换兼容皮肤时，已设置的 `bone_bloom`、`bone_distortion` 等状态原位保留；切换其他模型时重置。

### 加载准备、光影兼容与画面边界

- **加载时机与资源开销**：加载完整模型时（含选模界面的中央预览，不含普通列表缩略图），客户端就会提前准备好整套特效程序与贴图，即使某些效果很少触发或玩家关闭了特效。清理不用的声明、压缩大图可以有效加快切模速度并节省显存。模型加载完成后，首次触发和切换加权透明都无需再等这些资源（首帧仅需按当前分辨率分配临时图）。
- **资源重载与设备重置**：游戏重载资源包或图形上下文变化时，模型本体会继续显示，特效需等资源重新准备完毕，期间错过的短脉冲不会补播。
- **光影包亮度与边缘错位**：使用 Iris / Oculus 光影包时，如果泛光过亮，可在客户端调整 `OculusBloomMode`（`ALWAYS` 全额、`REDUCED` 减半、`OFF_UNDER_SHADERS` 光影下关闭）。光影的抗锯齿抖动（TAA）、水下扭曲或手部合并投影可能导致深度接触带、多人轮廓与身体掩码边缘出现局部错位，建议给接触带和边缘保留适度柔化过渡。
- **半透明物体的深度局限**：即使关闭光影包，世界深度也不一定记录每一层半透明物体（如水面、玻璃或已绘制头发）的精确前后顺序。
- **第一人称与身体掩码**：第一人称没有身体模型时，身体掩码全为 `0`（手部也不写入掩码）。如果自定义屏幕后处理只想在第三人称生效，在 `composite` 开头写 `if ((u_pipelineFlags & 2u) != 0u) return ysm_sample_scene(uv);` 即可放行。

### 客户端配置开关与设备限制

排查“为什么没显示”或为玩家编写使用说明时，可对照 `config/ysm-client.toml` 中 `[effects]` 的配置项：

| 配置项 | 默认值 | 说明与联动 |
| --- | --- | --- |
| `Enabled` | 仅 `HIGH` 档为 `true` | 特效总开关；关闭后停用模型特效与加权透明（完整模型仍会预备特效资源） |
| `BloomEnabled` | `true` | 控制发光图、`bone_bloom` 与所有发光输出；关闭时纯 `EMISSION` 几何被跳过，`OVERLAY_AND_EMISSION` 双路及内置预设仍保留表面颜色并正常计时 |
| `BuiltinWorldPresetsEnabled` | `true` | 控制边缘光、材质球高光、扫描溶解、星芒与多人轮廓；关闭后立即结束对应实例 |
| `DistortionEnabled` | `true` | 控制流场折射与 `bone_distortion` |
| `CameraFxEnabled` | `true` | 控制内建镜头演出（`camera_fx` / `camera_pulse`） |
| `WeightedOitEnabled` | `true` | 关闭时，使用 `WEIGHTED_OIT` 的几何特效自动退回 `ALPHA` 直接混合 |
| `CustomGeometryShadersEnabled` | `true` | 控制自定义 `geometry` 特效 |
| `CustomScreenPostEnabled` | `true` | 控制自定义 `screen` 后处理与本地身体掩码 |
| `OculusBloomMode` | `ALWAYS` | 光影包下的泛光策略：`ALWAYS` / `REDUCED` / `OFF_UNDER_SHADERS` |
| `BloomIntensityScale` / `BloomIntensityCap` | `1.0` / `4.0` | 全局泛光倍率（`0..2`）与封顶上限（`0..16`）；任一设为 `0` 等价关闭泛光 |
| `CameraFxIntensityCap` | `1.0` | 镜头通道强度封顶（`0..1`）；设为 `0` 时跳过镜头后处理 |

- **模型屏蔽优先**：`[general]` 中屏蔽自己、他人、投射物或载具模型时，对应主体的特效一并停用；但仅隐藏第一人称手臂（`DisableSelfHands`）**不会**关闭本地屏幕与镜头特效。
- **硬件与纹理门槛**：世界特效需要桌面 OpenGL 4.1 Core。显卡不支持某项能力或驱动拒绝某个着色器/贴图时，模型本体仍可正常显示，只跳过对应特效。但模型中**任意一张**贴图（包括未选用皮肤和未启用效果的贴图）只要超出设备最大纹理尺寸，整个模型都会在该设备上无法加载。联机排查设备限制与服务端扫描结果见[客户端诊断](../verification/resource-diagnostics.md)，更多已知画面边界见[世界特效已知问题](../status/known-issues/rendering.md#世界特效)。

## 7. 示例模型与调试方式

### 可运行示例

本页同级 `effects/` 目录提供了 9 个独立示例，共用一台每 3 秒挥臂一次的信号机模型。保持[生成脚本](effects/build.py)与同目录下的 JSON 和 `.frag` 片段在一起，用 Python 3.9 及以上版本运行（前 5 个均为零代码内置特效）：

```sh
# 零代码内置特效示例
python build.py fresnel beacon-fresnel
python build.py matcap beacon-matcap
python build.py dissolve beacon-dissolve
python build.py star beacon-star
python build.py contour beacon-contour

# 自定义着色器示例
python build.py shield beacon-shield
python build.py focus beacon-focus
python build.py grade beacon-grade
python build.py impact beacon-impact
```

把生成的目录放进游戏的 `ysm/model/`，单机执行 `/ysm model reload` 后切到对应模型；确认开启特效总开关、世界预设、Bloom、自定义几何与自定义屏幕后，在第三人称下观察即可（即使关掉总开关，信号臂仍会每 3 秒摆动一次）。

| 示例 | 包含文件 | 演示内容与观察方式 |
| --- | --- | --- |
| **边缘光**（`fresnel`） | [声明](effects/fresnel.json) | 转动视角观察外壳与机身的边缘光；关闭 Bloom 后机身亮度仍按 3 秒周期呼吸变化 |
| **材质球高光**（`matcap`） | [声明](effects/matcap.json) | 从斜上方转动视角观察流光亮点；可上下翻转生成的 `gloss.png` 对比高光方向变化 |
| **扫描与溶解**（`dissolve`） | [声明](effects/dissolve.json) | 正面可见橙色面板随噪声图溶解消失再恢复；蓝色机身共用同一张 `noise.png` 做扫描，只扫过亮边而机身始终保留 |
| **星芒**（`star`） | [声明](effects/star.json) | 天线顶端持续旋转的蓝白十字星芒，以及挥臂至 `0.8` 秒时臂端闪过的橙色单轴光刺；绕到背面可观察模型自遮挡 |
| **多人描边与轮廓光**（`contour`） | [声明](effects/contour.json) | 挥臂橙色外光晕、灯头蓝色旋转逆光边、其余部位黑色硬边；可与机身红色 `fresnel` 对比，区分“随光向转动”与“随视角夹角变化”的差异 |
| **护盾接触带**（`shield`） | [声明](effects/shield.json) / [片元](effects/shield.frag) | `hide_base` 能量壳 + 双路输出 + `ysm_depth_fade` 接触亮带 + `ysm_camera_fade` 近距淡出。斜向贴近墙面转动视角可见墙面交界亮带，拉近镜头时整体淡出 |
| **主体聚焦**（`focus`） | [声明](effects/focus.json) / [横向](effects/horizontal.frag) / [纵向](effects/vertical.frag) / [主合成](effects/focus.frag) | 用 `bone_groups` 将主体设为组 `7`（故意留出底座与挥臂作对照），以两张 `HALF` 临时图做分离模糊并排除前景像素。对准有纹理的墙面慢转即可看出主体清晰、背景柔焦 |
| **条带 LUT 调色**（`grade`） | [声明](effects/grade.json) / [片元](effects/grade.frag) | 用 `DATA` + `LINEAR` + `CLAMP` 采样 256×16 条带 LUT 图。默认 `swap.png` 互换红蓝使橙色灯头变蓝；换成同目录的 `identity.png` 可对照原色 |
| **触发式冲击波**（`impact`） | [声明](effects/impact.json) / [片元](effects/impact.frag) | 省略 `active`，仅由动画时间轴在 `1.0` 秒调用 `ysm.fx_pulse('impact', 1.2, 1.0);` 触发。演示 `u_fxProgress` 与 `u_fxArgs.x` 驱动的扩散波环，以及暂停时进度冻结 |

移植到自己模型时，把对应声明合入自己的 `effects.json`，保持相对模型根目录的文件路径，重映射骨骼名与 `bone_groups` 组号，并避免效果重名。

### 常用调试命令

| 命令 | 作用 |
| --- | --- |
| `/ysm model reload` / `/ysmclient model reload` | 修改配置或 GLSL 后热重载模型 |
| `/ysm model errors` / `/ysmclient model errors` | 查看骨骼名、贴图尺寸、JSON 字段与着色器校验报错 |
| `/ysmclient debug [目标]`（或按 `Alt+B`） | 开启调试悬浮窗，实时查看 Molang 降级警告与状态 |
| `/ysmclient molang execute <表达式>` | 即时在当前目标上执行一次 `ysm.fx_pulse`、`ysm.bone_bloom`、`ysm.camera_fx` 等语句，快速试手感，不必反复改动画 |
| `/ysm export <模型>` | 离线验证整套模型与所有特效片段、贴图，确认发布前无隐藏报错 |

## 8. 常见问题与排查

| 现象或报错提示 | 常见原因 | 处理方式 |
| --- | --- | --- |
| 进游戏完全看不到任何特效 | `[effects]` 的 `Enabled` 仅 `HIGH` 档默认开启；在第一人称下测了本体特效；某项分开关或强度上限被设成 `0` | 检查 `config/ysm-client.toml` 中 `[effects]` 总开关、分开关与上限值，并切到世界第三人称测试 |
| 放了 `skin_e.png` 但模型不发光 | `properties.origin_ver` 主版本 `< 3`；配套发光图扩展名与皮肤不一致；已导出的 `.mxc` 未重新导出；或骨骼被 `ysm.bone_bloom(bone, 0)` 关闭 | 新模型保持默认 `origin_ver`，或改用对象写法手动指定 `"emissive"`；修改后重新导出 `.mxc` |
| 用了 `ysmGlow` 或 `ysm.bone_glow`，但没有光晕 | 两者只提高方块光照亮度，不进入泛光管线 | 改配 `emissive` 贴图，或在动画中调用 `ysm.bone_bloom` |
| 很少触发的特效也让切换模型变慢 | 完整模型在首次显示前就会准备全部特效程序和贴图，关闭特效仍有这笔开销 | 删除不用的声明，压缩大图，合并可复用的着色器和贴图 |
| 配置了 `dissolve` 但模型没消失，只有亮边扫过 | `mode` 默认为 `SCAN`（仅扫描亮边） | 若要部件真正溶解消失，建专用骨骼设 `"mode": "DISSOLVE"` 并配合 `"hide_base": true` |
| 星芒看不见或一转角度就没了 | 星芒中心落在模型内部被自身方块挡住，或单目标超出 32 点名额 | 把空定位骨枢轴（或 `offset`）移到模型表面外侧，并控制同屏有效星芒点数在 32 以内 |
| 多人轮廓给特定部位配了彩色光晕，进游戏却全变成了黑边 | 省略 `groups` 的全选黑边写在了分组规则前面，抢先占用了所有分组 | 把指定 `groups` 的细粒度规则写在全选规则之前 |
| 动画播放一阵后，新触发的脉冲不再出现 | 脉冲被写进了持续循环的每帧更新，占满了单实体 `16` 活跃 / `32` 待处理名额 | 仅在一次性关键帧、状态进出回调或按钮动作中调用 `ysm.fx_pulse` / `ysm.camera_pulse` |
| 配置了超过 4 个自定义屏幕效果，后面的不显示 | 本地同时最多运行 `4` 个自定义屏幕实例（按声明顺序分配） | 合并同类调色/后处理，或用 `active` 条件与脉冲错开生效时间 |
| 屏幕后处理挡住了第一人称手部，或手部没受影响 | 开启 `uses_depth: true` 的屏幕效果在手部前执行，未开启的在手部后执行；光影下手部可能已提前合入世界 | 按需要调整 `uses_depth`；不希望影响第一人称时用 `u_pipelineFlags` 位 `2u` 放行 |
| 切到第一人称后，带身体掩码的柔焦把整屏都糊掉了 | 第一人称未绘制身体，掩码全为 `0` | 在 `composite` 开头判断 `(u_pipelineFlags & 2u) != 0u` 时直接返回 `ysm_sample_scene(uv)` |
| 重载报 JSON 字段错误、重复键或着色器校验失败 | `effects.json` 写了多余字段或重复键；片段写了 `#version`/`uniform`/`main()`；屏幕片段用了 `discard`；未声明对应 `uses_*` 就调用深度/场景/掩码采样 | 用 `/ysm model errors` 查看具体文件与行号，对照第 5 节补齐声明并删掉禁止语法 |
| 模型在部分玩家设备上无法加载，关特效也没用 | 某张皮肤、发光图或特效图单边超过该设备最大纹理尺寸，或单图面积超 `16,777,216` 像素（含未选皮肤与未启用效果） | 拆分或缩小超大长条图集，尽量把单边控制在 `4096` 以内 |
| 关掉特效后角色局部变透明或影子缺一块 | 对角色可见本体骨骼开启了 `"hide_base": true` | 仅对纯特效外壳或溶解专用骨开启 `hide_base`，不要用在本体骨骼上 |
| 开光影包后泛光刺眼，或接触带、轮廓边缘略有偏移 | 光影自身叠加泛光；光影抗锯齿抖动（TAA）与深度映射影响边缘精度 | 提示玩家将 `OculusBloomMode` 改为 `REDUCED` 或 `OFF_UNDER_SHADERS`；给接触带适当加宽柔化区间 |
