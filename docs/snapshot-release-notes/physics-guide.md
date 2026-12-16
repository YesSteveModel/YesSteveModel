# 视觉物理配置教程（面向创作者）

> [!WARNING]
>
> **快照期提示**
>
> 当前物理配置格式与 `.mxc` 容器尚未冻结，后续版本可能调整字段或默认手感。请保留原始模型与物理配置备份，并在快照期尽早测试反馈。

## 本文索引

- [1. 启用入口与生效范围](#1-启用入口与生效范围)
- [2. 单位与坐标](#2-单位与坐标)
- [3. 简单模式（推荐）](#3-简单模式推荐)
- [4. 用 Molang 动态调节物理](#4-用-molang-动态调节物理)
  - [用 Molang 调节三段发束](#用-molang-调节三段发束)
- [5. 高级模式（按需进阶）](#5-高级模式按需进阶)
- [6. 显隐、缩放与自动复位](#6-显隐缩放与自动复位)
- [7. 游戏内可视化调试](#7-游戏内可视化调试)
  - [调试命令](#调试命令)
- [8. 常见问题与排查](#8-常见问题与排查)

## 1. 启用入口与生效范围

在模型目录的 `ysm.json` 中，通过 `files.player.physics` 指定物理配置文件的相对路径（通常命名为 `physics.json`）：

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
      "physics": "physics.json",
      "texture": [
        "textures/default.png"
      ]
    }
  }
}
```

- **生效范围**：仅对玩家穿戴后的 `main` 模型生效。选模预览、卡片缩略图、第一人称手臂、FirstPersonMod 身体、投射物与载具均保持纯动画。调试时请穿上模型并切到世界第三人称。
- **视觉边界**：物理仅在客户端本地作为视觉表现运行，不影响玩法判定，不同玩家之间无互相碰撞；地形碰撞、IK 与载具物理暂未纳入当前版本。
- **重载与查错**：修改源文件后，单机执行 `/ysm model reload`（本机模型可用 `/ysmclient model reload`），再执行 `/ysm model errors` 或 `/ysmclient model errors` 查看配置错误。导出 `.mxc` 后，物理中的 Molang 表达式仍会按动作动态生效。
- **混用支持**：简单模式与高级模式可以写在同一个 `physics.json` 中并自然互相碰撞。

## 2. 单位与坐标

| 项目 | 约定 |
| --- | --- |
| 坐标系与长度 | 右手 **Y-up** 空间，单位为**米（m）**，`1 m = 1 MC 方块 = 16 模型像素`（1 像素 = `0.0625 m`） |
| 重力 / 质量 | 重力单位 `m/s²`（顶层 `gravity` 默认 `[0, -9.81, 0]`，模长上限 `100`）；质量单位 `kg` |
| 角度与旋转 | 所有角度一律用**度（deg）**；旋转字段支持 3 元 ZYX 欧拉角 `[rx, ry, rz]` 或 4 元四元数 `[x, y, z, w]` |
| 枚举大小写 | 所有枚举值（如 `mode`、`target_pose`、`shape.type` 等）均**不区分大小写** |
| 单模型上限 | 展开后刚体总数 `≤ 512`，关节与距离约束总数 `≤ 1024` |

**Blockbench 换算**：基岩几何中的 `pivot` 像素 `[x, y, z]` 换算到物理 JSON 为 `[-x, y, z] / 16` 米；骨骼旋转 `[rx, ry, rz]` 换算为 `[-rx, -ry, rz]` 度。

三条最省心的避坑原则：

1. **不要手算带父骨旋转的世界坐标**：优先使用简单模式；写高级关节时直接省略 `anchor_position`（自动取子骨枢轴）或填写 `anchor_bone`，避免父骨带绑定旋转时位置算偏。
2. **静止时留出间隙**：腿部/躯干碰撞体与裙摆、头发之间建议至少留出约 `0.01 m`（约 `0.16` 像素）间隙，代理太粗会在静止时就把贴身布料顶开。
3. **贴身服饰关弹性**：裙摆、衣片与身体碰撞体的 `restitution`（弹性）建议保持 `0`，减少贴身抖动。

## 3. 简单模式（推荐）

如果你熟悉 VRChat PhysBones 的思路，直接用 `colliders`（身体碰撞器）、`chains`（骨骼链）和 `chain_links`（链间拉结）即可为头发、双马尾、呆毛、耳饰、丝带、裙摆或披风配好物理，无需手算关节锚点。

### 最小可用模板

```json
{
  "colliders": [
    {
      "name": "head_collider",
      "bone": "Head",
      "shape": { "type": "SPHERE", "radius": 0.26 },
      "local_position": [0, 0.25, 0]
    },
    {
      "name": "torso_collider",
      "bone": "Body",
      "shape": { "type": "CAPSULE", "radius": 0.18, "half_height": 0.22 },
      "local_position": [0, 0.35, 0]
    }
  ],
  "chains": [
    {
      "root_bone": "HairBack_1",
      "endpoint_offset": "auto",
      "radius": [0.055, 0.035],
      "pull": 0.35,
      "spring": 0.25,
      "immobile": 0.2,
      "immobile_type": "WORLD",
      "gravity": 1.0,
      "gravity_falloff": 0.2,
      "limit_angle": 60,
      "collide_with_body": true,
      "self_collision": false,
      "inter_chain_collision": true
    }
  ]
}
```

### 选起链骨与处理分叉

- `root_bone` 填**第一根要开始摆动的子骨**，它的直属父骨必须保持纯动画（不能填模型最顶层根骨）。
- 如果一根分组骨（例如 `Hair`）下面挂着多条发束和发卡：
  - **想让整组跟着父骨一起摆**：用 `"root_bone": "Hair"`，并把发卡放进 `"ignore_bones": ["Pin"]`。
  - **想让分组骨只跟动画、各分支独立摆动**：改用 `"root_bones": ["HairL", "HairR"]`，每条分支各自独立计算深度曲线。
  - **想让某条分支用独立参数或单独开关**：拆成两条 `chains` 配置即可。

### 碰撞形状如何自动生成

- **恰有 1 个保留子骨**：沿当前骨与子骨的枢轴自动生成胶囊。
- **有多个保留子骨（分叉处）**：在当前枢轴生成球体，各子分支继续向下延伸。
- **叶骨或单骨挂件**：强烈建议设置 `"endpoint_offset": "auto"`，系统会自动朝直属方块重心方向延伸生成胶囊。若留空（默认 `[0, 0, 0]`），叶骨会退化为以枢轴为中心的球体，重力和移动加速度难以产生摆动力矩。复杂造型若自动估算不够贴合，进游戏开线框检查后改为显式向量 `[x, y, z]`（配合 `endpoint_space`）即可。

### 手感、限位与碰撞调参指南

- **回正与弹性**：`pull` 越大回正越快、手感越挺括（`0` 表示关闭弹簧，仅靠重力与限位）；`spring` 越小越干脆、越大回弹余摆越久；`linear_damping` 与 `angular_damping` 直接衰减速度，即使 `pull = 0` 也生效。不靠身体碰撞定位的硬质饰品可将 `max_pull_frequency_hz` 从默认 `5` 调高（最高 `15`），但裙摆等贴身布料调太硬会顶不动腿部碰撞体，建议谨慎调高。
- **重力与防甩飞**：站立时下垂过多，优先调高 `gravity_falloff`（正立时削弱重力，倾倒后仍自然垂落）；所有姿势都太重再调小 `gravity`（负值可做上飘效果）。跑跳时向后甩飞太剧烈，调高 `immobile`：`WORLD` 只抑制位移带来的惯性，`ALL_MOTION` 连同原地转头、挥臂引起的甩动一并抑制。
- **圆锥限位 vs 裙片不对称摆幅**：发束一般用 `limit_angle`（对称圆锥）。窄条裙摆、披风常用 `swing_limit`（与 `limit_angle` 互斥），可分别限制向内（`inward`）、向外（`outward`）和两侧（`side`）的摆角，配合 `twist_limit` 控扭转：

```json
{
  "collision_groups": ["body", "skirt", "hair"],
  "colliders": [
    { "bone": "Pelvis", "shape": { "type": "SPHERE", "radius": 0.12 }, "collision_group": "body" }
  ],
  "chains": [
    {
      "root_bones": ["LeftSkirt", "RightSkirt"],
      "radius": [0.02, 0.01],
      "endpoint_offset": "auto",
      "collision_group": "skirt",
      "ignore_groups": ["hair"],
      "swing_limit": { "normal": "radial", "inward": 5, "outward": 65, "side": 15 },
      "twist_limit": [-5, 5]
    }
  ]
}
```

  `normal` 默认为 `"radial"`，自动取父骨指向链根的水平方向作为外侧（如腰部父骨位于左右裙之间，两片裙摆会自动各自向外打开）；若父子骨上下垂直对齐，可显式指定模型空间方向（例如前披风写 `"normal": [0, 0, -1]`）。注意宽而硬的大片裙摆用胶囊盖不住两侧边缘，更适合用[高级模式](#5-高级模式按需进阶)的 `BOX` 刚体。
- **叠加在关键帧动画上**：`target_pose` 设为 `"ANIMATION"` 可让弹簧朝当前动画姿态回正。如果动画本身幅度很大，还需根据需求选 `limit_pose`：

| 想要的效果 | `limit_pose` | 说明 |
| --- | --- | --- |
| 始终挡住身体、防穿模 | 默认 `REST_POSE` | 限位框固定在绑定姿态，动画超界时仍会被止挡拦住 |
| 在大幅动作上叠加轻柔摆动 | `ANIMATION` | 限位框随动画一起转动（要求两端绑骨且平移锁零；若未写 `target_pose` 会自动设为 `ANIMATION`） |

  若关键帧瞬间大幅跳变，随动限位也会跟着瞬移，需要平滑效果请给动画补过渡。
- **碰撞分组与过滤**：可在顶层用 `collision_groups` 为最多 16 个组（编号 `0..15`）命名，支持数组按序编号（如 `["body", "skirt", "hair"]`）或对象指定编号（如 `{"body": 0, "hair": 3}`），组名区分大小写。之后在 `colliders`、`chains`、`rigid_bodies` 中即可直接填组名，并用 `ignore_groups`（黑名单）或 `collide_groups`（白名单，只碰列出的组）替代位掩码。注意白名单不能强行打开被 `collide_with_body: false` 或对方屏蔽的碰撞；没有非相邻段的短链建议设 `self_collision: false`。

> [!TIP]
> **沿链曲线写法**：下文标注“支持沿链曲线”的参数，均可写单个数值 `v`、起止数组 `[start, end]`，或分段控制点 `[[0, v0], [0.5, v1], [1, v2]]`（横坐标 `0` 为链根，`1` 为最深末端；单骨链直接取起点值）。

### `colliders`（身体碰撞器）字段

用于在头、躯干、四肢等纯动画骨骼上放置碰撞体：

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `bone` | 是 | — | 绑定的纯动画骨骼名（自身及祖先均不能绑定动态刚体） |
| `shape` | 是 | — | 支持 `SPHERE`（`radius`）、`BOX`（`half_extents: [hx, hy, hz]`）、`CAPSULE`（`radius`、`half_height`，沿局部 Y 轴） |
| `name` | 否 | `<bone>.collider` | 调试与引用名称 |
| `local_position` | 否 | `[0, 0, 0]` | 相对绑定骨枢轴的偏移（米） |
| `local_rotation` | 否 | `[0, 0, 0]` | 相对绑定骨朝向的局部旋转（度制 ZYX 欧拉角或四元数） |
| `collision_group` | 否 | `0` | 碰撞组名或编号 `0..15` |
| `ignore_groups` / `collide_groups` / `non_collision_mask` | 否 | 不追加 | 三选一，碰撞过滤 |
| `non_collision_set` | 否 | `0`（关闭） | 同集禁碰编号 `0..65535`，共享相同非零编号的刚体互不碰撞 |
| `restitution` / `friction` | 否 | `0` / `0.5` | 弹性 `[0, 1]` 与摩擦 `≥ 0` |
| `disable_when_hidden` | 否 | `true` | 骨骼整支隐藏时自动停用 |
| `active` | 否 | `true` | 是否启用（支持布尔值或 Molang） |

### `chains`（骨骼链）字段

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `root_bone` / `root_bones` | 二选一 | — | 首个参与摆动的子骨（或根骨名数组，不得含模型根骨或重叠写回） |
| `radius` | 是 | — | 碰撞半径（米，`> 0`），支持沿链曲线 |
| `ignore_bones` | 否 | `[]` | 排除指定骨骼及其子树（不可排除动态根或其祖先） |
| `endpoint_offset` | 否 | `[0, 0, 0]` | `"auto"` 或叶骨延伸向量 `[x, y, z]`（米） |
| `endpoint_space` | 否 | `LOCAL` | 仅配显式向量：`LOCAL` 随叶骨绑定旋转，`MODEL` 直接沿模型轴 |
| `mass` | 否 | `0.1` | 每段质量（kg，`> 0`），支持静态曲线 |
| `linear_damping` / `angular_damping` | 否 | `0.05` / `0.12` | 线/角阻尼 `[0, 1)`，支持沿链曲线 |
| `max_pull_frequency_hz` | 否 | `5` | 静态单值 `(0, 15]` Hz，与 `pull` 相乘决定回正硬度 |
| `mode` | 否 | `MODE_2_PHYSICS_BONE` | `MODE_2_PHYSICS_BONE`（锁根防脱缝，推荐）或 `MODE_1_PHYSICS` |
| `pull` | 否 | `0.35` | `0..1`，回正力度（支持沿链曲线） |
| `spring` | 否 | `0.25` | `0..1`，弹性与余摆（支持沿链曲线） |
| `immobile` | 否 | `0` | `0..1`，惯性抑制（支持沿链曲线） |
| `immobile_type` | 否 | `WORLD` | `WORLD` 抑制位移惯性；`ALL_MOTION` 以父骨为参考连同动作甩动一起抑制 |
| `gravity` | 否 | `1` | 重力倍数（支持沿链曲线，允许负值） |
| `gravity_falloff` | 否 | `0` | `0..1`，正立姿态重力衰减（支持沿链曲线） |
| `limit_angle` | 否 | `45` | `0..180`（度），圆锥最大摆角（支持沿链曲线，与 `swing_limit` 互斥） |
| `swing_limit` | 否 | 不启用 | 与 `limit_angle` 互斥；必填 `inward`、`outward`、`side`（`0..180` 度，支持静态曲线），可选 `normal`（默认 `"radial"` 或模型方向向量） |
| `limit_pose` | 否 | `REST_POSE` | `REST_POSE` 固定限位；`ANIMATION` 随动画转动限位 |
| `twist_limit` | 否 | `[-180, 180]` | `[min, max]`（度，`[-180, 180]`），绕骨骼主轴扭转限位 |
| `target_pose` | 否 | `REST_POSE` | `REST_POSE` 向绑定态回正；`ANIMATION` 向当前动画回正 |
| `restitution` / `friction` | 否 | `0` / `0.5` | 弹性 `[0, 1]` 与摩擦 `≥ 0` |
| `collision_group` | 否 | 自动分配 | 手动指定组名或编号 `0..15` |
| `ignore_groups` / `collide_groups` / `non_collision_mask` | 否 | 不追加 | 三选一，在基础互碰策略之外追加屏蔽 |
| `collide_with_body` | 否 | `true` | 是否与 `colliders` 碰撞 |
| `self_collision` | 否 | `true` | 链内非相邻段是否互碰（相邻段始终免碰） |
| `inter_chain_collision` | 否 | `true` | 是否与其他链互碰 |
| `disable_when_hidden` | 否 | `true` | 骨骼整支隐藏时自动停用 |
| `active` | 否 | `true` | 是否启用整条链（支持布尔值或 Molang） |

### `chain_links`（链间横向与斜向拉结）

用于把相邻骨骼链（如环状裙摆、多片披风）拉结在一起，防止大动作时撕裂或过度穿插：

```json
{
  "chain_links": [
    {
      "chains": ["FM", "FL", "LF", "LM", "LB", "BL", "BM", "BR", "RB", "RM", "RF", "FR"],
      "loop": true,
      "start_depth": 1,
      "stretch": [0.1, 0.2],
      "compress": 0.45,
      "pull": 0.5,
      "spring": 0.2,
      "shear": false
    },
    {
      "pairs": [["ribbon_l_2", "ribbon_r_2"]],
      "stretch": 0.1,
      "compress": 0.4
    }
  ]
}
```

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `chains` / `pairs` | 二选一 | — | `chains` 按有序根骨名逐层配对相邻链；`pairs` 显式列出刚体名对（分支链或跨层连接请用 `pairs`） |
| `loop` | 否 | `false` | 仅 `chains` 有效；`true` 时首尾闭合成环（至少 3 条链） |
| `start_depth` / `end_depth` | 否 | `1` / 无上限 | 仅 `chains` 有效；连接起止深度（单骨链需设 `start_depth: 0`） |
| `shear` | 否 | `false` | 仅 `chains` 有效；额外增加交叉斜向抗剪边（适合整片披风） |
| `stretch` / `compress` | 否 | `0.15` / `0.5` | 允许拉伸比例（`≥ 0`）与压缩比例（`[0, 1]`）；仅 `chains` 支持曲线 |
| `pull` / `spring` | 否 | `0.5` / `0.2` | 软限位回拉力度（`pull ∈ (0, 1]`）与回弹（`spring ∈ [0, 1]`）；仅 `chains` 支持曲线 |
| `hard_limit` | 否 | `false` | `true` 时改为硬距离限位（忽略 `pull` / `spring`） |
| `anchor` | 否 | `"center"` | `"center"` 挂在绑定态质心（推荐，无附加扭转）；`"pivot"` 挂在骨骼枢轴 |
| `disable_collisions` | 否 | `false` | 是否屏蔽被拉结两刚体之间的碰撞 |
| `active` | 否 | `true` | 是否启用该组拉结（支持布尔值或 Molang） |

## 4. 用 Molang 动态调节物理

需要让头发、裙摆或饰品随动作、状态或换装选项改变手感时，可以直接把支持动态化的数值换成 Molang 表达式。

### 用 Molang 调节三段发束

下面示例通过 Roaming 变量 `r.hair_mode` 切换三种效果：`0` 为常规垂落回正、`1` 为跟随动画大幅摆动、`2` 为关闭物理并交还纯动画（发束仍保持可见，恢复启用时从当前动画姿态零速接回）：

```json
{
  "chains": [
    {
      "root_bone": "HairBack_1",
      "radius": 0.025,
      "endpoint_offset": "auto",
      "active": "r.hair_mode != 2",
      "pull": { "curve": [0.8, 0.2], "multiplier": "r.hair_mode == 1 ? 1 : 0.5" },
      "spring": { "curve": [0.8, 0.8], "multiplier": "0.5" },
      "target_pose": { "animation_if": "r.hair_mode == 1" },
      "limit_angle": "r.hair_mode == 1 ? 60 : 25"
    }
  ]
}
```

- **曲线乘倍率**：链上支持曲线的动态参数可写成 `{"curve": [...], "multiplier": "<molang>"}`，每段按自身深度基值乘以动态倍率。
- **动态切换回正目标**：`target_pose` 支持 `{"animation_if": "<molang>"}`，条件为真时朝动画回正，为假时朝绑定态回正（要求两端均绑骨）。
- **向量逐分量写**：例如水下减重力可写成 `"gravity": [0, "v.swimming ? -2 : -9.81", 0]`。
- **写法注意**：物理表达式中不能调用动作函数（如修改骨骼颜色、触发事件等），尽量只读取已有的动画或 Roaming 变量；不要用 `null` 表示缺省。

### 支持表达式的参数速查

**1. 实时生效的参数（随动作与变量实时变化）**

| 位置 | 可写 Molang 的字段 |
| --- | --- |
| 顶层 | `gravity`（三轴逐分量） |
| `colliders` | `active`、`friction`、`restitution` |
| `chains` | `active`、`pull`、`spring`、`immobile`、`gravity`、`gravity_falloff`、`friction`、`restitution`、`target_pose`、`limit_angle`、`linear_damping`、`angular_damping` |
| `chain_links` | `active`、`stretch`、`compress`，以及软限位的 `pull`、`spring` |
| `rigid_bodies` | `active`，动态体的 `gravity_scale`、`gravity_falloff`、`linear_damping`、`angular_damping`、`immobile`，有形状时的 `friction`、`restitution` |
| `joints` | `active`、`target_pose`、`CONE` 的 `rotation_limit.cone_half_angle`、`spring` 的线/角频率、刚度、阻尼比或阻尼 |
| `distance_joints` | `active`、`min_distance`、`max_distance`、软弹簧的频率/刚度与阻尼比/阻尼 |

**2. 仅初始化生效的参数（尺寸、质量与固定角限）**

以下参数只在模型加载初始化时求值一次，播放中改变量不会立刻改变大小：

| 位置 | 仅初始化求值的字段 |
| --- | --- |
| `rigid_bodies` | 形状尺寸（半径、半高、盒半尺寸），有形 `Mode 0` 的 `local_position`，动态体的 `mass` |
| `colliders` | 形状尺寸、`local_position` |
| `chains` | `radius`（支持 `{"curve": ..., "multiplier": ...}`）、`twist_limit` 下界与上界 |
| `joints[].rotation_limit` | `twist_min`、`twist_max`，以及 `SWING_TWIST` 的 `swing_y_min`、`swing_y_max`、`swing_z_min`、`swing_z_max` |

如果希望玩家通过轮盘调整胸围/发束粗细等初始化参数，只需在轮盘写入脚本中调用 `ysm.require_reset()`，引导玩家点击**应用并重置**即可生效，详见[在轮盘中应用设置并重置](creators.md#在轮盘中应用设置并重置)。

另外，若某个刚体的 `local_position` 写了表达式，引用它的 `distance_joints` 必须显式填写对应端的 `anchor_a` 或 `anchor_b`，`chain_links[].pairs` 则必须设为 `"anchor": "PIVOT"`。

> [!IMPORTANT]
> **关掉的组件也会校验表达式**：即使某个刚体、链或约束设置了 `"active": false`，其中的 Molang 表达式仍会被检查。若初始化参数非法（如半径 `≤ 0`），整套物理将保持纯动画；若运行时动态参数非法（如 `min_distance > max_distance`），整套物理会暂时退回纯动画，等参数恢复合法后自动复位恢复。

## 5. 高级模式（按需进阶）

当需要**宽而硬的盒体衣片**、**自定义关节轴向**、**无骨中转配重**、**自定义点对点距离约束**，或导入外部 MMD 风格数据时，可在顶层编写 `gravity`、`rigid_bodies`、`joints` 与 `distance_joints`。

```json
{
  "gravity": [0, -9.81, 0],
  "collision_groups": ["body", "skirt"],
  "rigid_bodies": [
    {
      "name": "waist_anchor",
      "mode": "MODE_0_BONE",
      "bone": "Waist",
      "shape": { "type": "NONE" }
    },
    {
      "name": "skirt_front_1",
      "mode": "MODE_2_PHYSICS_BONE",
      "bone": "SkirtFront_1",
      "shape": { "type": "BOX", "half_extents": [0.08, 0.12, 0.02] },
      "local_position": [0, -0.12, 0],
      "collision_group": "skirt",
      "ignore_groups": ["skirt"],
      "mass": 0.15,
      "linear_damping": 0.2,
      "angular_damping": 0.4,
      "friction": 0.4,
      "immobile": 0.15,
      "immobile_ref_bone": "Waist"
    }
  ],
  "joints": [
    {
      "name": "skirt_front_1_hinge",
      "body_a": "waist_anchor",
      "body_b": "skirt_front_1",
      "anchor_rotation": [0, 0, -90],
      "rotation_limit": {
        "type": "SWING_TWIST",
        "twist_min": -10,
        "twist_max": 10,
        "swing_y_min": -15,
        "swing_y_max": 15,
        "swing_z_min": -5,
        "swing_z_max": 55
      },
      "spring": {
        "type": "FREQUENCY",
        "angular_frequency_hz": [2.2, 2.2, 2.2],
        "angular_damping_ratio": [0.9, 0.9, 0.9]
      },
      "target_pose": "REST_POSE",
      "disable_collisions": true
    }
  ]
}
```

### 三种刚体模式（`mode`）

| 模式 | 绑定骨骼 | 效果与典型用途 |
| --- | --- | --- |
| `MODE_0_BONE` | 必填，且须为纯动画骨 | 严格跟随动画；允许同骨挂多个；唯一支持 `shape.type = "NONE"`。用于身体碰撞体与关节根锚点 |
| `MODE_1_PHYSICS` | 可选（省略即无骨刚体） | 位置与旋转全由物理驱动；绑骨时同时写回平移与旋转。用于自由挂件、可拉伸部件、无骨配重 |
| `MODE_2_PHYSICS_BONE` | 必填（每骨至多 1 个动态体） | 旋转由物理驱动，位置每步贴紧父骨支点不脱节。用于头发、裙摆、披风（推荐） |

> [!NOTE]
> **Mode 2 父支点建议**：每个 `MODE_2_PHYSICS_BONE` 刚体都建议与沿骨树向上最近的带刚体祖先骨直连一条关节，且锚点位于子骨枢轴、三轴平移全锁 `[0, 0, 0]`。缺少该父支点时会触发重载警告，剧烈动作下可能出现根部脱缝。

### 刚体、关节与距离约束要点

- **刚体（`rigid_bodies`）**：`mode`、`shape` 必填，动态体还必填 `mass > 0`。`local_position` / `local_rotation` 默认 `[0, 0, 0]`；`linear_damping` / `angular_damping` 默认 `0`（范围 `[0, 1)`）；`restitution` / `friction` 默认 `0` / `0.5`，碰撞双方按数值**相乘**生效（任一方 `restitution` 为 `0` 即完全不弹跳）。碰撞过滤优先使用 `collision_groups` + `ignore_groups` / `collide_groups`；若直接写 `non_collision_mask`（16 位整数），第 `g` 位为 `1` 表示忽略组 `g`（双边对称生效，与 PMX 位义相反）。另支持 `gravity_scale`、`gravity_falloff`、`immobile`、`immobile_ref_bone`（须为纯动画骨）、`non_collision_set`、`disable_when_hidden`、`active`。
- **关节（`joints`）**：
  - `body_a`、`body_b` 可填从 `0` 开始的索引，或同文件内任意刚体（含 `colliders` 与 `chains` 生成体）的唯一 `name`；至少一端为动态体。
  - **锚点**：`anchor_position` 可省略——系统会优先取父子关系中的子骨枢轴，其次取唯一的 Mode 2 端，再次取 `body_b` 枢轴；也可显式写 `anchor_bone` 配合模型空间 `anchor_offset`（与 `anchor_position` 互斥）。`anchor_rotation` 默认 `[0, 0, 0]`，`translation_limit_min` / `max` 默认 `[0, 0, 0]`。
  - **旋转限位（`rotation_limit`）**：约定关节局部 **X 轴为扭转轴，Y / Z 轴为摆动轴**。支持 `SWING_TWIST`（可选 `twist_min/max`、`swing_y_min/max`、`swing_z_min/max`，均默认 `[-180, 180]`，允许不对称限位）与 `CONE`（必填 `cone_half_angle`，可选 `twist_min/max`）。
  - **弹簧（`spring`）**：支持 `FREQUENCY`（`linear/angular_frequency_hz`、`linear/angular_damping_ratio`）与 `STIFFNESS`（`linear/angular_stiffness` 及可选 `linear/angular_damping`，适合 MMD 导入，阻尼支持三元数组、单值或 `{"x":0,"y":0,"z":0}`）。
  - **其他**：`target_pose`、`limit_pose`（规则同简单模式）、`disable_collisions`（默认 `false`）、`active`。
- **距离约束（`distance_joints`）**：支持 `name`、`body_a`、`body_b`、`anchor_a`/`anchor_b`（缺省取两端绑定态质心）、`min_distance`/`max_distance`（缺省取绑定态间距）、可选 `spring`（`frequency` 或 `stiffness`，省略则为硬限位）、`disable_collisions`、`active`。

## 6. 显隐、缩放与自动复位

### 保持可见，只停物理（`active`）

| 写入 `"active": false` 的位置 | 停用范围 |
| --- | --- |
| `rigid_bodies` 或 `colliders` | 仅停用该刚体及依赖它的约束，不递归停用子骨 |
| `chains` | 停用整条链（含父锚、全部保留分支与内部关节），外部连接同步暂停 |
| `joints` 或 `distance_joints` | 仅停用该约束，不影响两端刚体与其他设置 |
| `chain_links` | 仅停用该组拉结边，各条链继续独立摆动 |

### 换装隐藏（`disable_when_hidden`）

默认开启（`true`），适合配合换装隐藏备用发型或服饰：

- 当祖先骨隐藏了整棵子树，或本骨同时隐藏了自身方块与子树时，刚体自动停用（退出碰撞、关联关节暂停）。
- 仅隐藏本骨方块但子树依然可见时，该骨与子骨的物理继续生效。
- 重新显示时，刚体按当前动画姿态**零速接回**，不会从隐藏前的位置飞回。
- 若希望碰撞体在骨骼隐藏时仍然生效，显式设 `"disable_when_hidden": false`。

### 骨骼缩放规则

- **零缩放停用**：绑定骨或其祖先任一轴缩放为 `0` 时，该分支下所有刚体一律停用。
- **正均匀缩放**：三轴相等的缩放（累计范围 `0.01..100`）会自动同步缩放碰撞形状、惯量与约束区间。
- **正非均匀缩放**（如呼吸、落地挤压）：`Mode 0` 与 `Mode 2` 可正常工作；**`Mode 1` 要求自身及所有祖先均为均匀缩放**。
- **避免非法缩放**：负缩放、累计缩放超出 `[0.01, 100]` 或对 `Mode 1` 施加非均匀缩放，都会导致整套物理回退纯动画，直到缩放恢复合法。

### 自动复位与远距离优化

- **自动复位**：首次加载、换模、跨维度、传送或大幅瞬移时，物理会自动零速复位。
- **换贴图不断摆**：仅切换同一模型的兼容贴图时，当前摆动姿态会原位保留。
- **多人性能优化**：多人同屏时，距离较远或位于相机视野外的其他玩家会自动降频或暂停物理；本地玩家与当前调试目标始终全速运行。

## 7. 游戏内可视化调试

### 调试命令

物理 HUD 与动画日志窗互斥；按 `Alt+P` 可拖动调整当前窗口位置与大小，滚轮调字号（按 `Esc` 或再次 `Alt+P` 退出编辑）。`select` 命令支持 Tab 自动补全，支持 `0` 起始索引或 `name`；纯数字名称加引号（如 `"1"`）即可按名称匹配。

| 命令 | 作用 |
| --- | --- |
| `/ysmclient physics debug` 或 `/ysmclient physics debug @s` | 开启本地玩家的物理线框与 HUD |
| `/ysmclient physics debug <玩家名\|UUID\|实体ID>` | 切换调试目标到指定在线玩家 |
| `/ysmclient physics debug off` | 关闭物理调试视图 |
| `/ysmclient physics layers <all\|bodies\|joints\|limits\|contacts>` | 仅显示指定线框图层：全部 / 刚体 / 关节 / 限位 / 接触 |
| `/ysmclient physics select node <索引或名称>` | 查看单个刚体的模式、停用原因、阻尼、重力、`immobile` 与碰撞组 |
| `/ysmclient physics select pair <刚体A> <刚体B>` | 检查两具刚体是否允许碰撞及当前是否接触 |
| `/ysmclient physics select constraint <索引或名称>` | 查看关节或距离约束的实时锚距、实测角、限位边界与弹簧参数 |
| `/ysmclient physics page <next\|prev\|页码>` | HUD 内容较多时翻页 |

### 线框与接触颜色说明

调试线框仅显示在世界第三人称视图中：

| 视觉元素 | 颜色含义 |
| --- | --- |
| 刚体形状 | **橙色** = `Mode 0`（动画锚/碰撞体）；**天蓝色** = `Mode 1`（全物理）；**草绿色** = `Mode 2`（锁根物理）；**灰紫色十字** = 已停用 |
| 选中高亮 | **亮黄色** = 选中的刚体 / 关节 / 体对 A 端；**洋红色** = 体对 B 端 / 选中关节 B 端 |
| 关节与限位 | **米白色** = 启用中的关节连线；**淡紫色** = 圆锥/摆扭限位或正常距离约束；**青色** = `ANIMATION` 回正目标轴；**橙色 / 天青色** = 距离约束拉伸超限 / 压缩超限 |
| 接触连线 | **红橙色** = 贴合或穿透；**浅蓝紫色** = 预测接触 |

如需录制一段动作的物理轨迹交由 AI 或离线脚本深度排查，见[视觉物理录制与离线诊断](physics-recording.md)。

## 8. 常见问题与排查

| 现象或报错提示 | 常见原因 | 处理方式 |
| --- | --- | --- |
| 关掉一条约束或链后，整套物理都失效（HUD 提示无有效样本） | 某个已关闭组件中的 Molang 表达式算出了非法值（例如 `min_distance > max_distance`） | 检查所有含表达式的字段（包括 `active: false` 的条目），修正越界或反序值，或直接删除无用条目 |
| 单骨发饰、耳朵几乎不动或垂不下来 | 叶骨未填 `endpoint_offset`，退化为枢轴球体，缺少重力力臂 | 加上 `"endpoint_offset": "auto"`，或显式填写朝末端的偏移向量 |
| 蹲下或躯干前倾时裙摆穿进腿里 | 回正太硬、固定限位挡住下垂、腿部代理间隙不足，或裙骨挂在了上半身 | 先调低回正、核对限位与腿部代理；若确实需要裙根跟随骨盆，先备份模型再改父骨并复查原有动画 |
| 给物理骨做了关键帧动画，进游戏被拉回原位 | 关节 `target_pose` 默认为 `REST_POSE`，或固定 `limit_pose` 拦住了动画摆幅 | 设为 `"target_pose": "ANIMATION"`；大摆幅动画同时设置 `"limit_pose": "ANIMATION"` |
| 播放某个动作时物理突然僵硬、退回纯动画 | 动画出现了负缩放、缩放超出 `[0.01, 100]`，或对 `Mode 1` 路径施加了非均匀缩放 | 看日志或 HUD 提示的报错骨骼名，修正缩放或将 `Mode 1` 改为 `Mode 2` |
| 头发或裙摆互相穿模 / 贴身剧烈抖动 | 碰撞组互相屏蔽、静止时代理已经重叠，或 `restitution` 过大 | 用 `/ysmclient physics select pair <a> <b>` 查碰撞许可与接触；留出静止间隙并将贴身件 `restitution` 设为 `0` |
| 报错：`model root ... has no animation parent` | 简单模式 `root_bone` 直接填了模型最顶层根骨 | 改为填第一根要摆动的子骨，让父骨充当锚点 |
| 重载告警：`有 N 个 Mode 2 刚体缺少在绑定骨枢轴处锁定平移的父关节` | 手写 `MODE_2_PHYSICS_BONE` 缺少与最近祖先刚体的锁零父关节 | 补上父关节（省略 `anchor_position` 或用 `anchor_bone` 自动对齐枢轴），不需要锁根则改用 `MODE_1_PHYSICS` |
| 报错：`Mode 0 bone must be purely animated` 或 `multiple dynamic bodies write the same bone` | 同一骨骼绑了多个动态刚体，或碰撞体 / `immobile_ref_bone` 挂到了动态骨下 | 每根动态骨至多 1 个动态刚体，碰撞体与惯性参考骨都挂在纯动画骨架上 |
| 报错：`collision policies cannot be represented by the 16 collision groups` | 超过 16 条链要求互斥且开启自碰，或手动组号与策略冲突 | 先消除同组冲突；没有非相邻段的短链将 `self_collision` 设为 `false` |

**改参数还是改骨架**：自动端点与胶囊只是近似代理，复杂裙片或异形发束务必穿上模型开线框核对静止与动作极值。单骨只能整体旋转，想要自然弯折请拆成 2–3 段骨骼；胶囊盖不住的宽硬衣片，改用高级模式 `BOX` 刚体并避免重复写回同一骨骼。
