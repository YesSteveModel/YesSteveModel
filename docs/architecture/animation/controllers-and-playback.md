# Controller、播放与声音触发

上级契约：[动画](overview.md#seam-contract)。

## 职责与边界

本页定义动作选择、播放推进与作者声音事件交接。内建代码、Bedrock 声明与混合覆盖 controller 共用同一实体私有时间线、效果门禁与骨骼输出边界。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| Processor 如何取得本次动作、状态和播放时间线？ | [动作选择与播放](#动作选择与播放) |
| 作者声音事件如何交给宿主播放，如何控制同 ID？ | [声音触发与宿主播放](#声音触发与宿主播放) |

### 共同规则

适用范围：[动作选择与播放](#动作选择与播放)和[声音触发与宿主播放](#声音触发与宿主播放)。

格式见 [Model Schema](../../standards/model-schema/assets-and-validation.md)；解析缓存不建独立生命周期。主时间线推进时活跃播放器消费到期指令帧与游标；Bedrock 条件为假或 Coded 返回 `PAUSE` 时仍消费游标并允许写变量/Roaming，但关指令 ACTION、声音与当轮骨骼混合。GUI 当前交互与悬停淡出可授指令 ACTION。连续采样与动画选择上限 `CONTEXT`，指令/on-entry/on-exit/coded predicate/动作入口上限 `ACTION`（共享函数继承入口许可）；observation 重算不重复动作与声音。

### 动作选择与播放

**边界与权威**

Controller 产出播放结果给 `AnimationProcessor`；动画存在性、来源身份与可缓存性归[客户端资源](../model-management/client-resources/overview.md)，解析缓存与播放状态寿命归当前实体使用。

**结果与保证**

#### 播放状态

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> BeginningTransition: select animation
    BeginningTransition --> Running: blend in complete
    Running --> Running: loop or hold
    Running --> EndingTransition: stop or replace
    EndingTransition --> Idle: blend out complete
```

- **模式与兼容**：支持循环、单次与保持末帧；重选当前动画不重启。手部 hold/use/swing 的 coded 播放按 `ModelOriginVersion`：`originVer < 19` 时 hold/use 强制循环、swing 强制单次，较新模型及默认补全动画始终用文件自身类型（不改共享 `Animation`，不影响 native UV）。
- 结束过渡从主时间线记录的关键帧采样起步，静音的主推进也会记录采样。额外渲染 pass 的骨骼采样只用于当次姿态。
- **穿戴录制**只在可能产出新世界样本的主推进借用本轮求值窗口。按实际处理顺序保留控制器名、子路径和层号，条件关闭混合但仍推进的实例也在内。同名层各记本次已求出的权重，不能从最终骨姿态倒推。控制器推进而没有活动项时交空表，仅复用队列重求时交 `null`。
- 运行段取回绕或停帧后的片段时间。入场取第零帧，出场混合保存的偏移，片段时间为空。过渡另记已用时间。Coded 的显式 `STOP` 切入出场的当轮还没重新取权重，该值为空，后续过渡才记录实际权重。取消时丢弃当轮记录。
- **Bedrock 状态机**从默认状态起步，按声明顺序选择首个成立的转移，检查空状态连续跳转中的环路。子控制器退出时使用自己的上下文，随后恢复父控制器上下文。缺少新子定义时停止使用旧定义。
- 同一状态的并行播放器共享过渡起点和入场姿态。进入状态时若图层尚未解析稳定，无法预知它会影响哪些骨骼，因此该层先保留全部骨骼的入场姿态。重试成功后按当前进度混合，避免把已混合的姿态再次作为起点。过渡已结束时从新动画的第零帧播放。活动动画改变时按声明顺序重建混合关系。
- **脚本控制器**按声明顺序取首个无参 F32 handler。发现、编译与绑定都用小写事件名，将控制器名中的 `.` 转为 `_ctrl_`。自定义后缀允许连字符和中文。`fp.arm_ctrl_misc` 与 `fp_ctrl_arm_ctrl_misc` 等别名先合并再按声明顺序编号。若已有 Bedrock 定义匹配该事件，沿用定义中的原名，避免从事件名反推并重复创建控制器。
- 显式返回和自然结束都按旧版规则处理。未执行 `return` 时取末表达式值，赋值取右值。结果向零截断后，2、3、4 分别继续、停止或暂停。其他结果（含 `ctrl.state_bypass`、未知值和缺值）以及未声明脚本的情况都执行 Java predicate。函数深度超限或普通执行异常按[求值失败](molang-runtime.md#求值失败)结束本次安装，已发动作保留。仅在动作选择窗口允许控制播放器，执行 Java predicate 时也沿用该窗口。

**所有权与时序**

#### 解析缓存与播放寿命

每个运行时的 Coded/Bedrock controller 缓存当前来源下已证实的成功与缺失结论（同 Bedrock controller 下各 player 共用，子 controller 独立），只复用解析结果、不共享播放进度与随机状态；命中不查 store 也不建 read batch。兼容换纹理刷新 view 并清绑定缓存及旧缺失跳过资格，原位保留时间线与游标；暂态失败不获跳过资格。使用结束先清缓存/播放/来源引用，再归还执行借用。

#### GUI 插值段的生命周期

普通 GUI 按通道建时间索引，稳定排序保留原帧序号以寻址线性与 Catmull–Rom 源值（重复端点取段依当前游标，远跳二分，浮点重算倒序保留下降边界失败时点）。插值段只缓存结构与表达式引用（采样重求值），双播放器可共借同段各自维护游标；兼容换纹理沿用，完整替换/退休清播放引用后归还。FULL 与 intrinsic 直接消费共享关键帧。

骨骼表达式在采样时借用所属控制器和播放器的上下文。同一骨骼的不同混合层可以有不同的 `q.anim_time`。状态转移根据上次推进结果判断，骨骼采样和额外观察读取本次推进后的时间与完成标志。上下文随采样退出，后置 watch 和物理参数无法观察到最后一层的播放状态。

#### 指令区间推进

离散指令沿主时间线实际经过区间保因果顺序。循环跨界与自然结束均先在旧轮末帧 `q.anim_time` 消费剩余指令，再重置指令与声音游标（同时停该动画作用域声音并跳过旧轮剩余声音帧）；循环继续消费落点周期截至采样点事件，完全跳过周期不补发；保持末帧停在已消费处。

**失败与拒收**

目标动画缺失时 player 回 idle，不随机 fallback；系统级回退见[默认模型](../model-management/client-resources/default-model.md)。

### 声音触发与宿主播放

**前置条件与输入**

Instruction 声音、状态声音与 `ysm.play_sound` 共用实体/controller 作用域；含 `:` 按 Minecraft 命名空间解析，其余精确匹配 target 不可变 sound map。

**结果与保证**

同 tick 按声明序触发。数字 ID（`0` 匿名）与字符串 ID（`"0"` 普通）分命名空间；非 `force` 重复同 ID 拒绝，`force` 先封旧句柄再播；`stop` 停同 ID，reset/retire 停全作用域。Bedrock 状态进入脚本后按声明序提交 `sound_effects`。交互预览仅悬停/键盘选中/中央显式选动画时接纳新声，失交互时跨作用域取消待播/在播；预览图生成与世界 owner 的 GUI 绘制静音，见[声音决策](../../product-decisions/decisions/model-sound.md#bcmodel-sound-triggers-play-audio)。

**所有权与时序**

接纳后读取、控制与终态归[音频子系统](../model-management/audio/overview.md)。

**失败与拒收**

sound map 缺条目仅拒当次；通道/设备拒绝或断粮不补播。

## 设计取舍

- **controller 层缓存解析结果**：免重复核验，同时隔离播放进度并保留来源替换/暂态失败重试路径。
- **声音触发与后端播放解耦**：本层只管事件与作用域，接纳后终态全交音频子系统，代价是不保证设备实际发声或补播。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `CodedAnimationController` / `HybridAnimationController` | 内建动作选择、coded 窗口与 `_ctrl_` 覆盖分发 |
| `BedrockAnimationController` | 声明式状态机、transition、子 controller 与 `sound_effects` |
| `AnimationPlayer` | 播放状态机、过渡混合、循环/末帧与指令/声音区间游标 |
| `AnimationProcessor` | 合成有序 controller 输出、通道复位与插值 scratch |
| `SoundInstanceManager` | 作用域 ID 映射、播放资格检查与句柄控制 |

验证与缺口：[动画问题](../../status/known-issues/animation.md)。
