# 视觉物理配置教程（面向创作者）

本文面向模型与动画创作者，说明如何在快照版中为玩家模型配置头发、裙摆、披风、丝带等次级视觉物理，涵盖简单模式快速配置、高级模式（MMD-Plus）精细调参、显隐与缩放联动，以及游戏内实时可视化调试。

> [!WARNING]
>
> **快照期提示**
>
> 当前物理配置格式与 `.mxc` 容器一样尚未冻结，后续版本可能调整字段或默认手感。请保留原始模型与物理配置文件的备份，并在快照期尽早测试反馈。

## 本文索引

- [1. 启用入口与生效范围](#1-启用入口与生效范围)
- [2. 坐标系、单位与基础上限](#2-坐标系单位与基础上限)
- [3. 简单模式快速上手（推荐入门）](#3-简单模式快速上手推荐入门)
- [4. 高级模式详解](#4-高级模式详解)
- [5. 骨骼显隐、缩放、LOD 与自动复位](#5-骨骼显隐缩放lod-与自动复位)
- [6. 游戏内可视化调试](#6-游戏内可视化调试)
- [7. 常见报错与排查](#7-常见报错与排查)
- [8. 已知问题与近期改进方向](#8-已知问题与近期改进方向)

## 1. 启用入口与生效范围

在模型目录的 `ysm.json` 中，通过 `files.player.physics` 指定一个相对路径的物理 JSON 文件（通常命名为 `physics.json`）：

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

- **生效范围**：仅作用于玩家模型。第一人称手臂、GUI 预览、投射物与载具均保持纯动画，不运行物理。
- **单一求解内核**：无论你使用简单模式还是高级模式，都会在加载时展开为同一套高级模式数据并在同一个物理引擎中求解，两者可以混用且自然互相碰撞。
- **能力边界**：物理模拟仅作为**视觉表现**运行在客户端本地：不影响玩法判定与服务端同步，不同玩家之间无物理碰撞；地形交互、IK、载具模拟暂未纳入当前版本。
- **热重载与排错**：修改 `physics.json` 后在游戏内执行 `/ysm model reload` 即可重载生效；若存在语法或参数错误，重载会拒绝该模型并给出报错，可通过 `/ysm model errors` 查看详情。

## 2. 坐标系、单位与基础上限

编写物理配置前，请先统一以下换算口径：

| 项目 | 约定 |
| --- | --- |
| 坐标系 | 右手 **Y-up** 模型空间，**无 Bedrock 历史 X/Y 轴反号** |
| 长度单位 | **米（m）**，换算关系为 `1 m = 1 MC 方块 = 16 模型像素`（例如 1 像素 = `0.0625 m`） |
| 质量 / 时间 / 频率 / 重力 | `kg` / `s` / `Hz` / `m/s²`；顶层 `gravity` 缺省为 `[0, -9.81, 0]` |
| 角度与旋转 | JSON 中所有角度一律使用**度（deg）**；旋转字段二选一：3 元素 ZYX 欧拉角 `[rx, ry, rz]`（度）或 4 元素四元数 `[x, y, z, w]` |
| 枚举大小写 | 所有枚举值（包括 `mode`、`target_pose`、`immobile_type`、`shape.type`、`rotation_limit.type`、`spring.type`、`chain_links[].anchor`）均**不区分大小写** |
| 单模型规模上限 | 展开后刚体总数 `≤ 512`、关节与距离约束总数 `≤ 1024`、重力模长 `≤ 100 m/s²` |

## 3. 简单模式快速上手（推荐入门）

如果你习惯 VRChat PhysBones 的配置思路，可以直接用顶层 `colliders`（身体碰撞器）和 `chains`（骨骼链）快速为头发、双马尾、呆毛、丝带、耳饰或披风添加物理，无需手算每个关节的锚点与局部矩阵。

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
      "endpoint_offset": [0, -0.18, 0],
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

### `colliders`（身体碰撞器）字段

`colliders` 用于在躯干、头部、四肢等纯动画骨骼上放置不可被撞飞的运动学碰撞体（展开为 `MODE_0_BONE` 刚体）：

| 字段 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `bone` | 是 | — | 绑定的纯动画骨骼名（自身及祖先均不能绑定动态刚体） |
| `shape` | 是 | — | 支持 `SPHERE`（`radius`）、`BOX`（`half_extents: [hx, hy, hz]`）、`CAPSULE`（`radius`, `half_height`，沿局部 Y 轴）；**不支持 `NONE`、`Inside` 或无限 `Plane`** |
| `name` | 否 | `<bone>.collider` | 调试与诊断用名称（缺省按绑定骨骼名自动生成） |
| `local_position` | 否 | `[0, 0, 0]` | 相对绑定骨 pivot 的偏移（米） |
| `local_rotation` | 否 | `[0, 0, 0]` | 相对绑定骨朝向的局部旋转（3 元度制 ZYX 或 4 元四元数） |
| `collision_group` | 否 | `0` | 碰撞组 `0..15` |
| `non_collision_mask` | 否 | `0` | 16 位非碰撞掩码（见第 4 节） |
| `non_collision_set` | 否 | `0`（关闭） | 同集禁碰编号 `0..65535`（见第 4 节） |
| `restitution` / `friction` | 否 | `0` / `0.5` | 弹性恢复系数 `[0, 1]` 与摩擦系数 `≥ 0` |
| `disable_when_hidden` | 否 | `true` | 绑定骨整支隐藏时是否自动停用（见第 5 节） |

### `chains`（骨骼链）字段

每条链会从 `root_bone` 起沿骨骼子树自动展开：先在 `root_bone` 的直属父骨上挂一个无形状锚点（自动命名为 `<root_bone>.anchor`），再为链上每一根保留骨骼生成动态刚体（自动命名为 `<bone>`）与圆锥弹簧关节（自动命名为 `<parent>.<bone>`）。以下支持“沿链曲线”的参数均接受单值 `v`、起止值 `[start, end]` 或递增曲线 `[[0, v0], [0.5, v1], [1, v2]]`（横坐标为沿链深度比例 `0..1`）。

| 字段 | 必填 | 默认值 | 效果与调参建议 |
| --- | --- | --- | --- |
| `root_bone` | 是 | — | 首个参与物理摆动的子骨。**必须存在直属纯动画父骨**，不能直接填模型根骨 |
| `radius` | 是 | — | 碰撞半径（米，`> 0`），支持沿链曲线 |
| `ignore_bones` | 否 | `[]` | 裁剪掉指定骨骼及其整棵子树，不生成刚体（不可裁掉 `root_bone` 或其祖先） |
| `endpoint_offset` | 否 | `[0, 0, 0]` | 末端叶骨在自身局部空间的延伸偏移（米）。给单骨吊坠或末端发梢设置一个非零偏移（如 `[0, -0.15, 0]`）可生成胶囊并提供重力力臂 |
| `mode` | 否 | `MODE_2_PHYSICS_BONE` | 链的刚体模式，可选 `MODE_2_PHYSICS_BONE`（锁定接缝，推荐）或 `MODE_1_PHYSICS` |
| `pull` | 否 | `0.35` | `0..1`（支持沿链曲线），回正力度。越大回复目标姿态越快、手感越挺括；`0` 表示关闭弹簧仅靠重力与限位 |
| `spring` | 否 | `0.25` | `0..1`（支持沿链曲线），弹性与余摆。越小越干脆（接近过阻尼），越大回弹晃动越持久 |
| `immobile` | 否 | `0` | `0..1`（支持沿链曲线），惯性抑制。数值越高，角色移动时越不容易向后甩飞 |
| `immobile_type` | 否 | `WORLD` | `WORLD` 仅抑制世界移动引起的惯性；`ALL_MOTION` 以链根父骨为参考，连同角色原地转头/挥臂等动作带来的惯性一并抑制 |
| `gravity` | 否 | `1` | 重力缩放倍数（支持沿链曲线，映射到 `gravity_scale`），允许负值做出上飘效果 |
| `gravity_falloff` | 否 | `0` | `0..1`（支持沿链曲线），姿态重力衰减。骨骼接近绑定态自然垂落方向时按比例削弱重力，适合在保持倾斜垂感的同时避免静止时被拉垮 |
| `limit_angle` | 否 | `45` | `0..180`（度，支持沿链曲线），最大摆动圆锥半顶角 |
| `twist_limit` | 否 | `[-180, 180]` | `[min, max]`（度，`[-180, 180]`），绕骨骼主轴的扭转限位 |
| `restitution` / `friction` | 否 | `0` / `0.5` | 弹性恢复系数 `[0, 1]` 与摩擦系数 `≥ 0` |
| `target_pose` | 否 | `REST_POSE` | `REST_POSE` 始终向绑定态回正；`ANIMATION` 向当前帧动画姿态回正（适合既有关键帧动画又想叠加物理柔化的部件） |
| `collision_group` | 否 | 自动分配 | 手动指定碰撞组 `0..15`；缺省时由系统根据互碰策略自动求解分组 |
| `collide_with_body` | 否 | `true` | 是否与 `colliders` 身体碰撞器互相阻挡 |
| `self_collision` | 否 | `true` | 链内非相邻段是否互相碰撞（直接由关节相连的相邻段始终免碰；当 `self_collision: false` 且 `inter_chain_collision: true` 时通过 `non_collision_set` 自动实现，不占用 16 个全局碰撞组） |
| `inter_chain_collision` | 否 | `true` | 是否与其他链互相碰撞 |
| `disable_when_hidden` | 否 | `true` | 绑定骨整支隐藏时是否自动停用 |

> [!TIP]
> **形状自动生成规则**
>
> - 某骨骼恰有 **1 个**保留子骨：以两根骨的 pivot 为端点自动生成胶囊（长度由两 pivot 间距决定）。
> - 某骨骼有**多个**保留子骨（分叉处）：在当前 pivot 生成球体，各子分支分别继续向下延伸。
> - **叶骨**（含单骨链）：若配置了非零 `endpoint_offset` 则向偏移点生成胶囊，否则在 pivot 处生成球体（球体在 pivot 上没有偏置重力力臂，单骨挂件建议填写 `endpoint_offset`）。

### `chain_links`（链间横向与斜向拉结）字段

用于把相邻骨骼链（如环状裙摆、多片披风）用原生欧氏距离约束拉结起来，防止大动作时裙摆撕裂或过度穿插，且锚点默认挂在刚体中心（零附加扭转力臂，不与主链圆锥限位冲突）。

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
| :--- | :---: | :---: | :--- |
| `chains` / `pairs` | 二选一 | — | `chains` 按有序 `root_bone` 列表逐层配对相邻链；`pairs` 显式列出 `[骨名或刚体名 A, B]` 对 |
| `loop` | 否 | `false` | 仅 `chains` 模式有效；`true` 时首尾闭合成环（至少 3 条链） |
| `start_depth` / `end_depth` | 否 | `1` / 无上限 | 仅 `chains` 模式有效；按链深度截断至两链较短长度，分支链请改用 `pairs` |
| `shear` | 否 | `false` | 仅 `chains` 模式有效；额外生成相邻层交叉斜向抗剪边（适合厚重整片披风） |
| `stretch` | 否 | `0.15` | 允许拉伸比例（`≥ 0`，支持深度曲线）：`max_distance = rest * (1 + stretch)` |
| `compress` | 否 | `0.5` | 允许压缩比例（`[0, 1]`，支持深度曲线）：`min_distance = rest * (1 - compress)` |
| `pull` / `spring` | 否 | `0.5` / `0.2` | 软限位回拉强度（`pull ∈ (0, 1]` → `6 × pull Hz`）与回弹（`spring ∈ [0, 1]`），均支持曲线 |
| `hard_limit` | 否 | `false` | `true` 时使用硬距离限位（忽略 `pull` / `spring`） |
| `anchor` | 否 | `"center"` | `"center"` 挂在刚体绑定态质心（零扭转力臂）；`"pivot"` 挂在骨骼枢轴 |
| `disable_collisions` | 否 | `false` | 是否屏蔽被拉结两刚体间的形状碰撞 |

## 4. 高级模式详解

当需要**前后左右不对称摆动限位**、**无骨中转刚体**、**自定义点对点距离约束**，或对接外部工具导出的 MMD 风格数据时，可直接在 `physics.json` 顶层编写 `gravity`、`rigid_bodies`、`joints` 与 `distance_joints`。

高级模式可以与简单模式共存于同一文件：展开时会完整保留 `rigid_bodies` 与 `joints` 的原始索引，随后按声明顺序追加 `colliders` 与 `chains` 生成的刚体和关节；且高级模式 `joints` / `distance_joints` 的 `body_a` / `body_b` 可通过唯一名称直接引用 `rigid_bodies`、`colliders` 或 `chains` 生成的刚体。

### 高级模式片段示例

```json
{
  "gravity": [0, -9.81, 0],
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
      "collision_group": 2,
      "non_collision_mask": 4,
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
      "anchor_position": [0, 0.72, -0.14],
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

| 模式 | 绑定骨骼 | 驱动方式 | 典型用途 |
| --- | --- | --- | --- |
| `MODE_0_BONE` | 必填，且必须为**纯动画骨**（自身与祖先均无动态刚体） | 严格跟随动画位置与旋转；允许同一骨骼绑定多个 `Mode 0`；唯一允许 `shape.type = "NONE"` | 身体碰撞代理、关节根部锚点 |
| `MODE_1_PHYSICS` | **可选**（省略即无骨刚体） | 位置与旋转均完全由物理求解；绑骨时同时写回骨骼平移与旋转 | 自由摆件、无骨中转配重、可拉伸挂件 |
| `MODE_2_PHYSICS_BONE` | 必填（每根骨至多 1 个动态刚体） | 旋转由物理驱动，位置每步与父支点骨骼对齐，写回时平移增量为零 | 头发、裙摆、披风等要求根部不脱节的部件 |

> [!NOTE]
> **Mode 2 父支点建议**：对于每个 `MODE_2_PHYSICS_BONE` 刚体，建议在沿骨树向上最近的带刚体祖先骨上直接连接一条**锚点位于子骨 pivot 且三轴平移上下限均为 `[0, 0, 0]`** 的关节。缺少该父支点时重载会发出警告（仍允许加载与导出），但剧烈动作下可能出现根部脱缝。

### 刚体关键参数说明

- **必填与默认值**：`mode`、`shape` 为必填，动态刚体（`Mode 1`/`2`）还必填 `mass > 0`。其余常用字段均提供默认值：`local_position` 默认 `[0, 0, 0]`、`local_rotation` 默认 `[0, 0, 0]`、`collision_group` 默认 `0`、`non_collision_mask` 默认 `0`、`linear_damping` / `angular_damping` 默认 `0`、`restitution` 默认 `0`、`friction` 默认 `0.5`。
- **碰撞分组、掩码与同集禁碰**：`collision_group` 为 `0..15`；`non_collision_mask` 为 16 位无符号整数（`0..65535`），**第 `g` 位（`1 << g`）为 `1` 表示忽略与组 `g` 的碰撞，`0` 表示允许碰撞**，且**双边对称生效**（只要 A 忽略 B 或 B 忽略 A 就不发生碰撞）。注意这与 PMX 原始位义相反。可选 `non_collision_set`（`0..65535`，默认 `0` 关闭）：共享相同非零 `non_collision_set` 的两具刚体互不碰撞，不占用 16 个碰撞组。
- **阻尼与材质**：`linear_damping` / `angular_damping` 取值 `[0, 1)`，按连续指数衰减计算（兼容 `0.99` 这类 MMD 高阻尼写法，运行期上限钳位至 `0.9999`）。接触的 `restitution`（`[0, 1]`）与 `friction`（`≥ 0`）均按碰撞双方数值**相乘**合并——只要任意一方 `restitution` 为 `0` 就完全不弹跳，适合贴身裙摆防抖。
- **可选扩展字段**：`name`、`non_collision_set`（默认 `0`）、`gravity_scale`（默认 `1`）、`gravity_falloff`（`[0, 1]` 默认 `0`）、`immobile`（`[0, 1]` 默认 `0`）、`immobile_ref_bone`（缺省退回实体根；必须为纯动画骨）、`disable_when_hidden`（默认 `true`）。

### 关节关键参数说明

- **连接与标架**：`body_a`、`body_b` 支持从 `0` 开始的刚体数组索引或文件内任意刚体（含 `rigid_bodies`、`colliders`、`chains` 自动命名体）的唯一 `name` 字符串（不可相同，至少一端为动态刚体）；`anchor_position` 必填，`anchor_rotation` 默认 `[0, 0, 0]`，均声明在**绑定态模型空间**中；`translation_limit_min` / `translation_limit_max` 默认 `[0, 0, 0]`（米，须满足 `min ≤ max`）。
- **旋转限位（`rotation_limit`，二选一）**：底层无万向节锁，约定关节局部 **X 轴为扭转/主轴**，**Y / Z 轴为摆动轴**：
  - `SWING_TWIST`（摆扭四棱锥）：`twist_min`、`twist_max`、`swing_y_min`、`swing_y_max`、`swing_z_min`、`swing_z_max` 均可选（度，`[-180, 180]`，下界默认 `-180`、上界默认 `180`，允许不对称限位，如裙片向外可摆 `55°`、向内限 `-5°`）。
  - `CONE`（圆锥）：必填 `cone_half_angle`（度，`[0, 180]`）；可选 `twist_min`、`twist_max`（度，`[-180, 180]`，默认 `-180` / `180`）。
- **弹簧驱动（`spring`，二选一）**：
  - `FREQUENCY`（推荐手调，手感不随质量变化）：`linear_frequency_hz`、`linear_damping_ratio`、`angular_frequency_hz`、`angular_damping_ratio` 均可选，缺省为 `[0, 0, 0]`（均 `≥ 0`）。
  - `STIFFNESS`（MMD 风格，适合工具导入）：`linear_stiffness`、`angular_stiffness` 均可选，缺省 `[0, 0, 0]`（均 `≥ 0`）；可选 `linear_damping`、`angular_damping`，支持 3 元数组 `[x, y, z]`、单数值简写或分轴对象 `{"x": 0, "y": 0, "z": 0}`（缺省为 `0`）。
- **回正目标与禁碰**：
  - `target_pose`：默认 `REST_POSE`（绑定态相对姿态）；设为 `ANIMATION` 时弹簧回正目标跟随当帧未写回的纯动画姿态（**仅当 `body_a` 与 `body_b` 均绑定骨骼时允许使用**；硬限位仍以绑定态标架为准）。
  - `disable_collisions`：默认 `false`；设为 `true` 时强制屏蔽这对端点刚体之间的碰撞。
- **距离约束（`distance_joints`）**：与 `joints` 共享 1024 条总约束上限。支持 `name`、`body_a`、`body_b`、`anchor_a`/`anchor_b`（缺省取对应刚体绑定态质心）、`min_distance`/`max_distance`（缺省取两点绑定态间距）、可选 `spring`（`frequency` 的 `frequency_hz > 0` + `damping_ratio ≥ 0` 或 `stiffness` 的 `stiffness > 0` + `damping ≥ 0`，省略 `spring` 表示硬限位）、`disable_collisions`（默认 `false`）。

## 5. 骨骼显隐、缩放、LOD 与自动复位

### 换装与骨骼隐藏（`disable_when_hidden`）

很多模型会通过动画或 Roaming 开关隐藏备选发型、外套或裙子。物理刚体的 `disable_when_hidden` 默认开启（`true`）：

- **什么时候停用**：当绑定骨的**祖先隐藏了子树**，或**本骨同时隐藏了方块与子树**时，该刚体自动停用（退出碰撞、停止受力，关联关节同步暂停，零残留冲量）。
- **什么时候保持启用**：如果动画**仅隐藏了本骨方块，但其子树依然可见**，该骨及其子骨的刚体（包括简单链的父锚）会继续正常工作。
- **恢复显示**：重新显示时，刚体会按当刻动画位置与姿态**零速接回**，并刷新 `immobile` 速度历史，不会从隐藏前的位置飞回或甩爆。
- 若希望某个碰撞体在对应骨骼隐藏时依然生效，可显式设置 `"disable_when_hidden": false`。

### 骨骼缩放约束

运行期动画对物理骨骼施加缩放时，需遵循以下规则：

- **零缩放停用**：若绑定骨或其祖先任一轴缩放为 `0`，该分支下**所有**刚体一律停用（即使设置了 `disable_when_hidden: false`）。
- **正均匀缩放同步**：三轴相等的正均匀缩放（累计缩放因子 `s ∈ [0.01, 100]`）会精确同步缩放碰撞形状尺寸、质心偏移、转动惯量、关节平移限位以及距离约束区间。
- **正非均匀缩放受控降级**：纯动画躯干做呼吸/落地挤压拉伸（正的非均匀缩放）时，挂在其下的 **Mode 0 碰撞体与 Mode 2 物理链**会自动以精确挂载位置 + 体积守恒等效标量缩放 `(sx·sy·sz)^(1/3)` 降级运行，不再触发整帧闪烁回退；**Mode 1 物理骨**因需逆映射局部平移，仍要求自身及祖先均匀缩放。
- **非法缩放保护与诊断**：若出现**负缩放**、超出 `[0.01, 100]`，或 Mode 1 遭遇非均匀缩放，当帧物理会中止并回退纯动画（下次合法帧自动复位），日志及 `/ysmclient physics debug` 概览面板会明确指出触发回退的原因与具体骨骼名。

### 多人同屏预算与客户端 LOD

客户端配置 `[physics]` 节控制同屏多玩家物理开销（本地玩家与当前调试选中目标始终豁免为全频运行）：

- `Enabled`（默认 `true`）：全局物理开关。
- `MaxDistance`（默认 `32` 格）：超过该距离的其他玩家暂停物理并回退纯动画。
- `ReducedRateDistance`（默认 `16` 格）：介于此距离与 `MaxDistance` 之间的其他玩家按帧奇偶交错半频步进。
- `MaxActivePlayers`（默认 `16`）：除豁免目标外，按距相机最近优先同时激活的远程玩家上限。
- `OffscreenGraceTicks`（默认 `30` ticks）：位于相机后方盲区超过宽限时长后自动暂停物理，重新转回视野自动复位恢复。

### 自动复位与状态保持

- **自动零速复位**：首次加载、换模、跨维度、瞬移或长距离移动插值（单步位移 `≥ 16` 方块），以及游戏严重卡顿（相邻帧间隔 `≥ 0.25 s`）时，物理会自动在目标姿态零速复位，防止拉扯炸模。
- **换贴图不重置**：仅切换同一模型的兼容贴图时，现有物理姿态与摆动状态会原位保留。

## 6. 游戏内可视化调试

快照版内置了单目标客户端物理调试视图，方便在不离开游戏的情况下检查碰撞体位置、关节限位、隐藏/缩放状态与真实接触情况。**调试默认关闭，关闭状态下对性能零额外开销。**

### 调试命令

| 命令 | 作用 |
| --- | --- |
| `/ysmclient physics debug` 或 `/ysmclient physics debug @s` | 开启本地玩家的物理调试叠加与 HUD |
| `/ysmclient physics debug <玩家名\|UUID\|实体ID>` | 切换到指定在线玩家的物理调试视图（同时仅跟踪一名玩家） |
| `/ysmclient physics debug off` | 关闭调试视图并释放调试采样 |
| `/ysmclient physics layers <all\|bodies\|joints\|limits\|contacts>` | 仅显示指定图层：全部 / 刚体 / 关节 / 限位 / 接触 |
| `/ysmclient physics select node <索引或名称>` | 选中单个刚体，HUD 显示其模式、尺度/停用原因、阻尼、重力、`immobile`、碰撞组、掩码与同集禁碰组 |
| `/ysmclient physics select pair <刚体A> <刚体B>` | 检查任意两具刚体的静态碰撞许可（组掩码、同集禁碰组与禁碰关节）及上一主步实际接触状态 |
| `/ysmclient physics select constraint <索引或名称>` | 选中单个关节或距离约束（距离约束按顺位排在 6DOF 关节之后），HUD 显示角色、实时锚距、实测角/缩放后距离边界与弹簧参数 |
| `/ysmclient physics page <next\|prev\|页码>` | HUD 内容超出屏幕高度时翻页查看 |

> [!TIP]
> `select` 命令支持 Tab 自动补全，既可以输入从 `0` 开始的索引，也可以输入 `name`；若存在重名条目，直接使用数字索引即可；若某个条目的 `name` 本身是纯数字，用引号括起（如 `"1"`）即可按名称匹配。

### 线框与接触颜色说明

调试线框仅绘制在世界第三人称视图中（GUI、第一人称、阴影与 `F3+B` 均不显示）：

| 视觉元素 | 颜色含义 |
| --- | --- |
| 刚体形状 | **橙色** = `Mode 0`（动画锚/碰撞体）、**天蓝色** = `Mode 1`（全物理）、**草绿色** = `Mode 2`（物理+锁根）、**灰紫色十字** = 已停用（隐藏或零缩放） |
| 选中高亮 | **亮黄色** = 当前选中的刚体 / 关节 / 体对 A 端；**洋红色** = 体对 B 端 / 选中关节的 B 端 |
| 关节与限位 | **米白色** = 启用中的关节连线；**淡紫色** = 圆锥/摆扭四棱锥限位或区间内距离约束；**青色** = `ANIMATION` 回正目标轴；**橙色 / 天青色** = 距离约束拉伸越过 `max_distance` / 压缩低于 `min_distance` |
| 接触连线 | **红橙色** = 贴合或穿透（`TOUCHING`）；**浅蓝紫色** = 预测接触（`SPECULATIVE`） |

## 7. 常见报错与排查

| 现象或报错提示 | 常见原因 | 处理方式 |
| --- | --- | --- |
| 重载告警：`有 N 个 Mode 2 刚体缺少在绑定骨枢轴处锁定平移的父关节` | 手写 `MODE_2_PHYSICS_BONE` 刚体未与最近带刚体祖先骨建立锚在子 pivot 且平移全锁 `[0, 0, 0]` 的关节 | 补上父关节并核对 `anchor_position`（米）与子骨 pivot 一致；若确实不需要锁根，改用 `MODE_1_PHYSICS` |
| 报错：`model root ... has no animation parent` | 简单模式 `chains[].root_bone` 直接填了模型最顶层根骨 | 改为从真正需要摆动的子骨开始，让其父骨充当锚点 |
| 报错：`Mode 0 bone must be purely animated` 或 `multiple dynamic bodies write the same bone` | 同一骨骼绑定了多个动态刚体，或把 `Mode 0` / `immobile_ref_bone` 绑到了某个动态刚体的子骨上 | 保证每根动态骨至多 1 个 `Mode 1`/`2` 刚体，且碰撞体与惯性参考骨都挂在纯动画骨架上 |
| 报错：`collision policies cannot be represented by the 16 collision groups` | 超过 16 条链设置了 `self_collision: true` 且 `inter_chain_collision: false`，或显式 `collision_group` 与策略冲突（`self_collision: false` 且 `inter_chain_collision: true` 已通过 `non_collision_set` 自动避开 16 组上限） | 合并行为一致的链策略，或通过显式 `collision_group` 手动规划分组 |
| 头发或裙摆互相穿模 / 剧烈弹开 | `non_collision_mask` 屏蔽了目标组、共享了相同的非零 `non_collision_set`、`disable_collisions` 误开，或 `restitution` 过大 | 用 `/ysmclient physics select pair <a> <b>` 直接确认静态碰撞许可与实时接触状态；贴身服饰建议将 `restitution` 设为 `0` |
| 给物理骨做了关键帧动画，但进游戏被拉回原位 | 关节 `target_pose` 默认为 `REST_POSE` | 将关节或简单链的 `target_pose` 改为 `"ANIMATION"`，并配置适当的 `pull` / 弹簧频率 |
| 播放某个动作时物理突然变僵硬、退回纯动画 | 动画施加了负缩放、累计缩放超出 `[0.01, 100]`，或对 `Mode 1` 物理骨及其祖先施加了非均匀缩放（正非均匀缩放对 `Mode 0`/`Mode 2` 会自动降级） | 查看日志或 `/ysmclient physics debug` 概览提示的报错骨骼名，修正非法缩放或将 `Mode 1` 改为 `Mode 2` |

## 8. 已知问题与近期改进方向

当前仍存在几处“格式能表达、但创作者无法可预测地写出结果”的边界。

### 坐标与锚点空间

手写 `anchor_position` / `local_position` 时，左右不对称的部件（左裙片、单侧发饰、左右手碰撞体）容易出现“一侧通过、另一侧报缺少父关节”。原因是几何在烘焙时对 X 做了镜像，校验按烘焙后的坐标比较。近期方向是让解析按 Blockbench 坐标读入并自动换算，同时在报错里给出期望值。当前做法：以 `/ysmclient physics debug` 显示的位置为准；或先让对称部件通过，再把另一侧的 X 取反核对。

### 动画与硬限位

`target_pose: ANIMATION` 只改变弹簧的回正目标，硬限位仍以绑定态为基准。因此给已有动画的骨骼加物理时，动画摆幅一旦超过 `limit_angle` / `twist_limit`，物理会把动画夹住，表现为动作中突然变僵或回弹。近期方向是允许限位相对动画目标表达，并在加载期对“动画摆幅超过限位”给出告警。当前做法：先统计该骨在全部动画里的最大摆幅，把限位放到不小于它；限位放大后，回正主要交给 `pull` / `spring`。

### 平板类部件的限位标架

简单链的关节标架由骨骼方向自动生成，“扭转 / 摆动”三个轴与模型的 pitch / yaw / roll 没有稳定对应；对竖直下垂的裙片、披风，方向基本不可预测。近期方向是给 `chains` 提供按模型轴限位的选项。当前做法：裙摆、披风改用高级模式，`anchor_rotation: [0, 0, 0]` 的 `SWING_TWIST`（X = 前后摆、Y = 偏航、Z = 侧摆），前后摆用不对称限位。

### 代理形状与 pivot 可信度

简单链的代理形状由 pivot 连线决定，pivot 不在网格中轴时（吊牌、悬挂饰物、被拖到原点的发束）代理与网格无关；而只有绑定旋转为零的骨才允许改 pivot，否则网格会跟着移动。近期方向是允许按段覆盖代理位置与形状，并在加载期提示“该骨 pivot 偏离网格质心”。当前做法：先量 pivot 与所属立方体质心的距离，偏得远的骨改用高级模式手写盒体或胶囊。

### 参考系与骨骼层级

`Mode 2` 的父支点必须是沿骨树向上最近的带刚体祖先骨，因此裙摆、披风的参照系由它挂在躯干还是骨盆之下决定，无法只靠配置改挂另一支；弯腰、蹲下时躯干倾斜会连带整条铰链。近期方向是允许显式指定纯动画锚点骨，只保留“锚点在子骨 pivot、三轴平移全锁”的几何要求。当前做法：把这类部件在模型里挂到骨盆骨下；已挂在躯干下的模型只能接受倾斜，并用更大的相对限位补偿。

### 代理半径与静止姿态

`Mode 2` 的平移锁在父枢轴，代理被顶到时只能靠旋转让位。代理比静止间隙粗会持续顶开，把静止姿态改成“被撑开”的样子，看起来像绑定姿态本身变了。近期方向是加载期给出“代理与身体或相邻件在静止态重叠”的诊断。当前做法：半径按静止时的间隙取值，宁小勿大；贴身服饰把 `restitution` 设为 `0`。

### 碰撞组织

`collision_group`、`non_collision_mask`（与 PMX 反相）、`non_collision_set` 三套机制并存，全局只有 16 个组。近期方向是作者面改用命名碰撞层，编译期再降到组与掩码。当前做法：按“件”分组（例如身体 `0`、裙片 `2`、头发 `3`、尾巴 `4`、饰品 `5`），同一件内部用 `non_collision_set` 互斥，不同件之间用掩码；裙片之间不要靠互碰维持闭合，改用 `chain_links`。

### 离线预览与批量校验

目前只能在游戏内 `/ysm model reload` 后用调试命令逐项检查，没有批量姿态校验或穿模报告。近期方向是提供无头预览：指定若干动画帧、跑定长物理，输出关节角、代理穿模、接缝偏移与 pivot 体检。当前做法：按最小改动迭代，配合 `/ysmclient physics debug`、`layers` 与 `select pair`；同屏多人时看到物理降级或暂停属于 LOD 预期行为（参数见第 5 节），不要据此调配置。
