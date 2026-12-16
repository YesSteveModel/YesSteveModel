# 穿戴物理录制分析

把本目录和 `.jsonl` 录制复制到任意机器，在本目录用 Python 3.10 或更高版本运行。只依赖标准库。下面用 `wear.jsonl` 代指客户端 `/ysmclient physics record status` 报告的成功文件。

```sh
python analyze.py wear.jsonl > summary.json
python analyze.py wear.jsonl --pair 0 2 --joint 0 --threshold overlap_m 0.01
python analyze.py wear.jsonl --body Panel --bone Panel --direction 0 -1 0 --threshold final_down_deg 10
python analyze.py wear.jsonl --seam LockBase Lock --offset-a 0.04 0 0 --offset-b 0.04 0 0 --joint 1 --start 25 --end 70 --threshold change_m 0.01
```

先读 `summary.json` 顶层的 `bones`、`bodies`、`joints` 和 `distance_joints`，用自己录制的下标或名称替换示例参数。不同录制要分别查表。每张表从 0 编号，`--distance 0` 取距离表的首项，在 HUD 的编号为 `joints` 长度。纯数字当下标，用 `name:123` 查名为 123 的对象。重名时按提示改用下标。

## 先找可疑时段

默认 `summary` 按每个对象的正峰值 `peak` 降序排列。`index`、`time_s` 和 `action` 是首次出现峰值的原样本下标、交回秒数和动作。约束的 `by_action` 另列复位和实际推进各自的正峰值。复位尚未求解。指定对象后，`summary` 为 `null`，`curves` 按原下标逐点列出实测值，包括零值、播放实例及根运动。可合用不同选择器，每种选一项。

- **穿模**。先看 `allowed` 里步末重叠较深的体对。`blocked` 另列禁碰体对，`blocked_by` 给出掩码来源、相同非零禁碰集及禁碰关节。用 `--pair` 回查峰值附近。未采样为 `UNSAMPLED`。主步曾有实际接触 `TOUCHING` 或预测接触 `SPECULATIVE` 时，步末可以已分开。反之，`NO_MANIFOLD` 也不能排除步末重叠。停用、无形状或两端都非动态时 `overlap_m` 为空，见 `unavailable`。
- **下落飘衣**。用 `--bone` 给衣片指定原几何空间中的非零方向，如向下的 `0 -1 0`。对照纯动画和合成方向相对世界向下的角，再对照同一步的根与参考骨速度、`--body` 的阻尼前重力倍率和接触、`--joint` 的驱动与角限。参考骨取纯动画枢轴，无指定参考骨时取实体根。速度差为本步减前步，单位仍为 m/s。
- **转身断发**。先用 `--seam` 比较两个枢轴，再加偏移量检查远离转轴的接缝。原几何点需先计入方块变换，尚未施加骨旋转。若在 Blockbench 导出的基岩几何中，测点减各自枢轴得到像素差 `(dx,dy,dz)`，传入米值 `(-dx/16,dy/16,dz/16)`。点位在模型空间，`change_m` 为合成间距减纯动画间距。仅藏本骨时 `visible=false` 仍可量点。零缩放、无效姿态或祖先隐藏子树会使点位为空。一般的枢轴距和锚距可以非零，只有平移全锁零时才给出接缝误差 `locked_gap_m`。

`animations` 为空数组表示本轮推进无播放项，`null` 表示仅复用队列。播放权重不直接等于某条轨道对骨的贡献。代理与测点都无法判断最终网格可见性，仍需核对作品几何和画面。

## 查曲线和连续超限段

| 选择器 | 可用于 `--threshold` 的曲线字段 |
|---|---|
| `--root`，其他曲线也附带 | `vy`、`delta_vy`、`turn_deg` |
| `--pair A B` | `overlap_m` |
| `--body ID` | `reference_vy`、`reference_delta_vy`、`gravity_factor` |
| `--joint ID` | `anchor_m`、`locked_gap_m`、实测 `cone_angle`、固定圆锥的 `actual_excess_deg` 与动画目标的 `request_deg`、`request_excess_deg` |
| `--distance ID` | `distance_m`、到距离闭区间的偏离量 `deviation_m` |
| `--bone ID` | 局部物理转角 `local_delta_deg`、合成局部相邻转角 `step_deg` |
| `--bone ID --direction X Y Z` | `animation_down_deg`、`final_down_deg`、`direction_delta_deg` |
| `--seam A B` | `animation_m`、`final_m`、`change_m` |

对不同字段可重复传 `--threshold 字段 数值`。严格大于才计入 `intervals.字段.runs`。每段给出含端点的 `first`、`last`、样本数 `count` 和从第二个点累加 `dt_s` 的 `span_s`。复位、失败或对应测量中断都切段。指定 `--start` 和 `--end` 后跨度只取选区内的步长，首点差分仍可用选区外的连续前点。角度用度，长度用米。相切或近共线时，录制精度与双精度计算误差可能产生极小正值。工具不加容差，按实际关心的量级设阈值。

完整早停文件按已录前缀分析。`reason` 是停止原因，`events` 保留全录失败事件，`coverage.count=0` 表示所选范围无样本。读取器逐行检查全文件，含选区外的引用和尾部计数。损坏时报错并非零退出，标准输出不返回部分结果。默认分析会先筛除包围盒不交的体对。代理密集时仍可能逐样本比较全部体对，已知对象可直接指定以跳过全量排名。

运行 `python -B test_analyze.py -v` 可用手造短文件复查几何、时间和读取错误。
