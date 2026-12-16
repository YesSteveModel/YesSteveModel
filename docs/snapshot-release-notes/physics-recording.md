# 视觉物理录制与离线诊断

当游戏内实时线框与 HUD 难以判断瞬时穿模、下落抬升或急转身断缝的成因时，可录制单名玩家在世界中的物理采样轨迹（`.jsonl`），交由离线分析脚本或 AI 协助定位问题。

## 录制命令与文件产出

把穿戴目标模型的玩家切到世界第三人称，开录后重做一遍问题动作（建议把动作前后的几步也录进去）。游戏暂停、没有世界物理更新或仅打开背包界面时，样本数可能暂时不变，此时仍可手动停止录制。

```text
/ysmclient physics record start @s 120
/ysmclient physics record stop
/ysmclient physics record status
```

- **目标与样本上限**：`start` 默认录制自己，默认上限为 `600` 个成功样本。若要指定样本上限（`1..1200`），必须先写目标（例如 `start @s 120`；单写 `start 120` 会把 `120` 视为实体 ID）。目标支持玩家名、UUID 与实体 ID；纯数字玩家名需加引号（如 `start "120"`）。
- **单目标限制**：同一时间只允许录制一名玩家；若当前已开启另一名玩家的物理调试视图，须先执行 `/ysmclient physics debug off`。录制时临时开启的调试观察会在结束后自动撤销，手动开启的调试视图则会保留。
- **读取时机**：`start` 回执中的路径仅为预告路径。请等待 `/ysmclient physics record status` 报告写出成功，再读取游戏目录下 `config/ysm/physics-recordings/` 中对应的 `.jsonl` 文件。上一份文件仍在写出时不能开启新录制；写出失败的残缺文件不可用于分析。
- **自动停录条件**：达到样本上限、手动 `stop`、切换调试目标、`debug off`、更换模型安装（含轮盘“应用并重置”生效）、离开世界、求解故障、事件过多或写出队列积压都会自动停止录制。仅切换兼容贴图不会中断录制。只要写出报告成功，即便 `end.reason` 为 `BACKLOG` 或 `REPLACED`，已录到的前缀样本仍可正常分析。若动作未录全，可缩短准备时间或降低录制时的帧率后重录。

## 录制文件（JSONL）格式与读数要点

录制文件采用 UTF-8 编码，每行一个 JSON 对象。首行 `header` 记录模型与物理定义摘要。若因完整重选导致 `end.reason` 为 `REPLACED`，该文件仅包含旧安装的数据；新安装需重新执行录制后分别对比有效区间。

- **编号规则**：骨骼、刚体、6DOF 关节、距离约束各自从 `0` 开始独立编号，停用项同样占位。`slots[k]` 指明 `delta[k]` 写回的骨骼，`pose` 按全骨表排列。注意游戏内 HUD 将距离约束接在 6DOF 关节之后连续编号（例如有 5 个 6DOF 关节时，HUD 索引 `5` 对应录制文件中的 `distance_joints[0]`）。
- **单位约定**：位置与尺寸为米（`m`），重力为世界轴 `m/s²`，角度为度（`deg`），四元数为 `[x, y, z, w]`。

| 字段 / 记录 | 判读要点 |
| --- | --- |
| `sample.index`、`frame` | 仅为新交回的世界物理样本连续递增编号；相对开录的渲染帧号可能跳跃或重复，因此 `120` 个样本不固定对应 `2` 秒 |
| `time_s`、`dt_s` | `time_s` 为开录至交回的秒数（含暂停）；`dt_s` 为实际推进步长。首条 `ADVANCE` 可能承接开录前的运动；`RESET` 步长为 `0`，仅摆放起姿尚未求解 |
| `event` | 异常/故障事件不占样本号。优先查看 `reason` 与可用的 `diagnostic` 骨骼定位。遇到 `event` 或 `RESET` 须断开差分，不能跨段补算速度 |
| `active`、`enabled` | 分别为当轮作者开关状态与实际参与求解状态。若 `active` 为真而 `enabled` 为假，查 `disable_reason`（如零缩放、隐藏或端点停用）。停用锚点仅作预览参考 |
| `null` | 表示不适用或未测得，不可当作 `0` 处理（例如首步无根位移；复用队列时 `animations` 为 `null`，推进过但无播放项时为 `[]`） |
| `end` | 核对成功样本数、事件数与停止原因。峰值记录最早出现的下标。关节锚距仅统计参与求解时的距离，只有 `translation_locked = true` 时该距离才代表锁零误差。接触峰值仅统计采样过接触的步，未触碰为 `0`，从未采样为 `null` |

## 常见离线排查命令与脚本

离线分析工具位于源码的 `tools/physics_recording/` 目录（需 Python 3.10+，仅依赖标准库；完整选择器与阈值选项见该目录下的 `README.md`）。

先对录制文件生成总览，查看对象表（`bones`、`bodies`、`joints`、`distance_joints`）与各指标峰值，再按实际名称或下标定向展开曲线：

```sh
python analyze.py <recording>.jsonl > summary.json
```

### 1. 动作穿模（代理重叠与碰撞许可）

检查指定身体碰撞体与布料刚体之间的重叠量，同时对照关节驱动与限位：

```sh
python analyze.py crouch.jsonl --pair <collider> <cloth_body> --joint <joint_id> --threshold overlap_m 0.01
```

输出示例片段：

```json
{"index": 23, "pair": {"blocked_by": [], "contact": "NO_MANIFOLD", "overlap_m": 0.1}}
```

- 若 `blocked_by` 非空，优先检查其中列出的碰撞掩码、同集禁碰组或禁碰关节；
- `TOUCHING` 表示步内存在实际接触，`SPECULATIVE` 表示预测接触，`NO_MANIFOLD` 表示整步无接触流形，`UNSAMPLED` 表示未采接触；
- 代理重叠仅反映碰撞形状位置，不等同于可见网格穿透，仍需结合线框核对代理是否覆盖实际受压网格。

### 2. 下落飘衣或异常抬起

传入布料在原始几何空间中沿垂落方向的方向向量（例如向下为 `0 -1 0`），对比纯动画与物理合成后相对世界向下的夹角：

```sh
python analyze.py fall.jsonl --body <cloth_body> --bone <cloth_bone> --direction 0 -1 0 --joint <joint_id> --threshold final_down_deg 10
```

输出示例片段：

```json
{"index": 71, "root": {"vy": -18.109}, "body": {"reference_vy": -18.109, "gravity_factor": 1}, "bone": {"animation_down_deg": 12, "final_down_deg": 20.71, "direction_delta_deg": 8.71}}
```

对照前后步的根速度、参考骨速度变化、阻尼前重力倍率（`gravity_factor`）、接触、驱动与限位，即可区分问题源自原始动画偏转还是物理响应。注意三维方向夹角通常不能直接用两个向下夹角相减。

### 3. 急转身接缝分开

先不加偏移检查两骨枢轴，再在远离转轴的贴合点加偏移量测接缝分离。若在 Blockbench 导出的基岩几何中量取测点，先计入方块自身变换，在施加骨骼变换前用测点减各自枢轴得到像素差 `(dx, dy, dz)`，换算为米值 `(-dx/16, dy/16, dz/16)`：

```sh
python analyze.py turn.jsonl --seam <parent_bone> <child_bone> --offset-a 0.04 0 0 --offset-b 0.04 0 0 --joint <joint_id> --threshold change_m 0.01
```

输出示例片段：

```json
{"index": 29, "joint": {"locked_gap_m": 0.000000202}, "seam": {"animation_m": 0, "final_m": 0.038849, "change_m": 0.038849}}
```

若 `locked_gap_m` 接近 `0` 而远处测点 `change_m` 较大，说明锁零锚点并未漂移，分离是由骨骼大角度旋转或接缝几何覆盖不足引起。

### 4. 检查固定圆锥限位是否与动画目标冲突

当 `limit_pose` 为 `REST_POSE` 且 `target_pose` 为 `ANIMATION` 时，可用以下脚本检查动画请求的摆角是否超出固定圆锥半角（保存为 `cone.py`，运行 `python cone.py crouch.jsonl <关节名或索引>`；纯数字名称使用 `name:123`）：

```python
import json, math, sys

path, key = sys.argv[1:]
with open(path, encoding="utf-8") as stream:
    header = json.loads(next(stream))
    ids = [i for i, j in enumerate(header["joints"])
           if (i == int(key) if key.isdecimal() else j["name"] == key.removeprefix("name:"))]
    if not ids:
        raise SystemExit("No matching joint")
    for line in stream:
        step = json.loads(line)
        if step["type"] != "sample":
            print(step["type"], step["reason"])
            continue
        for i in ids:
            spec, j = header["joints"][i], step["joints"][i]
            if not (j["enabled"] and spec["limit"] == "CONE"
                    and spec["limit_pose"] == "REST_POSE" and j["target_pose"] == "ANIMATION"):
                continue
            q, actual, limit = j["target_rotation_cs"], j["cone_angle"], j["cone_half_angle"]
            if None in (q, actual, limit):
                continue
            x, y, z, w = q
            vx, vy, vz = 1 - 2*(y*y + z*z), 2*(x*y + w*z), 2*(x*z - w*y)
            request = math.degrees(math.atan2(math.hypot(vy, vz), vx))
            print(step["index"], step["time_s"], step["action"], i, limit,
                  request, request > limit, actual, actual > limit)
```

输出列依次为：样本下标、交回秒数、动作类型、关节下标、半角上限、动画请求角及是否越界、实测锥角及是否越界。先看动画请求是否已超限，再看实测偏离量；不要把浮点尾差或 `RESET` 步的起姿误判为求解故障。该换算仅适用于固定圆锥（`limit_pose: REST_POSE`），不适用于随动角限（`limit_pose: ANIMATION`）或回正到绑定态的步。

## 配合 AI 排查的建议

- 用 `--start` 和 `--end` 截取异常时段（例如 `--start 20 --end 60`），连同问题动作描述、对应的 `physics.json` 片段及游戏内线框截图一起提供给 AI；分享前注意检查模型与动画名称。
- 提问时明确现象、关注对象与排查目标，例如：“急转身时样本 27–57 的发根测点间距比纯动画多出 1 cm 以上，请对照关节 1、父子骨与播放动画，区分锚点漂移还是旋转导致的分离，并给出一个可单独验证的修改建议。”
- 每次只改一个参数并重新应用，再用相同动作、视角、测点与阈值复录对比。按动作阶段对比 `intervals` 超限跨度、峰值与实际画面，不要假定两份录制文件的同一下标对应同一时刻。
