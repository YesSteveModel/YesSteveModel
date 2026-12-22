# 实体模型使用与生命周期

上级契约：[动画](overview.md#seam-contract)。

## 职责与边界

实体生命周期根协调指派、完整安装、求值调度与同步借用；[客户端资源](../model-management/client-resources/overview.md)仅交付 Ready 与 lease，不发布实体私有态。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 指派、Ready 候选与完整安装何时成立或结束？ | [模型使用与完整安装](#模型使用与完整安装) |
| 调度方何时交出/收回更新态，GUI 许可允许什么？ | [执行权与任务交接](#执行权与任务交接) |

### 共同规则

适用范围：[模型使用与完整安装](#模型使用与完整安装)和[执行权与任务交接](#执行权与任务交接)。

- 只读资产与 `AnimationStore` 跨实体共享（[退休](../model-management/client-resources/overview.md#动画资源所有权与退休)），预览池见[客户端展示](../client-presentation/overview.md)；单实体独占执行权仅覆盖本 owner 私有态，不冻结实时游戏对象或外模组 provider。
- **严重错误优先级**：公开等待先接回任务再投影；普通异常不遮蔽 `ThreadDeath`/非 OOM `VirtualMachineError`（投影与退休同抛以退休为主）；本地 sink/手臂严重错误止同批后续、保已应用效果并归还他项（[失败边界](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)）。

### 模型使用与完整安装

**边界与权威**

#### 对象寿命与模型使用

显式选择、重选或清空均建独立操作身份，兼容换纹理沿用原操作。`EntityModelBinding` 分离当前选择与生效安装，等待新目标期间续用合法旧安装。

| Owner | 上级生命周期 | 私有态与结束 |
|---|---|---|
| 世界玩家/投射物/载具 | Entity capability / provider | 私有态与 lease；宿主失活/卸载结束 |
| GUI 卡片/预览/生成 | 所属页面或单次 preview | 独立 owner 与 `FakePlayer`；页面/操作/世界结束退休 |
| 第一人称手臂与背景 | `FirstPersonArmBinding` | 独立动画态、lease 与三输出槽；配对终止释放（[渲染](../rendering/overview.md)） |

**前置条件与输入**

#### 候选与兼容条件

- **原子发布与替换**：完整安装可在实体任务中完成，[安装独占的设备资源](../../development/client-frame.md#按使用者划分渲染资源)留到渲染线程首次使用。世界特效的动态输入由会话采样，绘制使用帧快照和设备流缓冲。`FrameInstallation` 只交接安装候选，未绘制就替换不会留下安装专属 GL 对象。`InstalledModel` 单点发布目标/lease、身份与会话，准备期对外不可见，发布后通知或收尾失败不回滚。兼容换纹理复核同操作/owner、旧安装健康且无借用后原位换 `ResourceHolder`、撤旧输出并沿用 `AnimationSession`（暂停仍检 Ready）；完整替换重建会话与模型年龄，留实体时钟与主采样基线（结束使用清空）。
- **多姿态槽与调试**：玩家 `AnimationSession` 按[姿态来源](../integration/overview.md#宿主输入与绘制借用)隔离输出与按需建世界的 `PlayerPhysicsSession`，共用只读计划（重绑撤输出、保历史与故障）。穿戴调试绑单次安装并冻结派发身份，切关由主线程先撤选择再走原任务交接解绑（[调试呈现](../rendering/overview.md#视觉物理增量与绘制借用)）。
- **交付**：世界主线程固定请求与 subject，将 lease 交求值执行者；GUI 预留 `GuiTask`，窗口内由 `GuiTask.install` 接走候选。

**结果与保证**

#### 指派、请求与安装关系

```mermaid
flowchart TD
    U["未指派：保留宿主"] -->|"领域显式指派"| Q["当前请求"]
    Q -->|"完整安装成功"| M["Matching：匹配当前请求"]
    Q -->|"等待或失败且旧安装合法"| R["Retained：世界继续旧使用"]
    Q -->|"humanoid 无合法旧安装"| D["DefaultSubstitute：默认替代"]
    Q -->|"scoped replacement 无可用安装"| H["保留或恢复宿主"]
    M -->|"请求变更"| R
    R -->|"最新请求完整安装成功"| M
    D -->|"最新请求完整安装成功"| M
```

LocalPlayer 入世界获常驻 intrinsic lease，远端等首有效指派后调度（[远端等待](../network/player-state.md#远端安装等待与消费)）。连续请求留旧安装、迟到候选自关；受连接许可约束者按实装与请求双 ID 登记，任一拒即标退役；GUI 以 Matching 判 3D 有效。

#### 安装发布结果

```mermaid
flowchart LR
    Ready["Ready 与接收者独立 lease"] --> Candidate["私有完整候选"]
    Candidate -->|"失败或激活前过期"| Reject["只关闭候选"]
    Candidate -->|"独占执行者验证并发布"| Current["当前完整安装"]
    Current --> Borrow["同步绘制回调借用"]
    Current --> Seal["撤销效果与输出资格"]
    Seal --> End["对应 get 完成且绘制借用退出"]
    End --> Release["释放私有状态与自身 lease"]
```

候选构造期拒重入切模、reset、retire 与求值；换 store 仅承接同主体位置历史。

#### 查询与借用

事实与能力查询纯只读无副作用，外部 hook 返回后须重查。已标退役的世界安装于下次正常绘制借用前结束（玩家转 intrinsic，载具/投射物归宿主）。

**所有权与时序**

#### 安装接纳与 Busy

激活复核捕获身份防迟到覆盖。`tryInstallation()` 遇待交接任务（含未 `get`）、绘制借用或候选占位返 Busy（调用方留 lease）；交付与归还经 `FrameEffects` 于读者全退后发布。

#### 暂停、reset 与 retire

| 事件 | 当前使用 | 后续资格 |
|---|---|---|
| body 屏蔽 / 玩家禁显 | 保 producer 推进 / 弃当次绘制、留安装 | 绘制许可独立恢复 |
| 载具/投射物类别禁用 | 结束替换与需求，归宿主 | 留指派，解除重建 |
| `reset` / `reload`（`final`） | 结束当前使用 | 留指派；`reset` 留失败，`reload` 清本 owner |
| `retire`（`final`）/ 失活 | 撤指派并结束使用 | 永久终结，不复活 |

`AnimationParallelTicker` 弱登记世界实体、任务与投影期持强引用，宿主离场即 `retire`。须经原 `Future.get`/GUI 批次收回且最外层绘制借用退出后物理释放（回调内先撤资格，遇中断先汇合再恢复标志）。拆装按 会话 → 表达式借用 → 时钟/角色 → lease 依次清理，单步失败不阻后续；[JVM 退出](../runtime/overview.md#jvm-进程退出)直接放弃。

#### 世界特效交接

`AnimationSession` 独占特效状态与骨覆盖（双精度创时减算防漂移，兼容换纹理沿用并撤旧交付）。[采样](overview.md#世界特效采样)仅暂存，须本轮求值、同步、清理、物理与提取全成功且原安装有效才提交并凭安装标识回传 `WorldEntityUpdates`，主线程复核调用、安装与配置版本（镜头不等正文，观察只借只读数组）。屏蔽优先于更新、配置按关闭计数阻断清理；同安装共享 `EffectPresentation` 标记，屏蔽、结束、重绑或[联机撤权](../model-management/sessions/overview.md#新使用资格)永久撤销供渲染线程检标，[帧交付](../integration/overview.md#世界特效交接)仍复核来源与配置。

#### 完成样本的发布与结束

`SubjectSampleAccess` 挂 `Entity` 存不可变纯值，唯一发布者为 canonical world body；主轮求值、`endEval` 与清理全成功且原安装有效才原子发布（Extract 失败不撤）。换装留槽，结束 `clearEndedUse` 清槽并拒迟到。

#### 世界玩家视觉物理

主线程先派发载具（匹配者 Extract 后交座位快照供乘客组合世界根，[座位与物理根](../rendering/overview.md#载具座位与物理根)），再按距离、远端预算与后方宽限期分玩家 LOD（本地与调试目标豁免预算，全局关仍生效）。单安装共享[物理绑定](../model-management/client-resources/overview.md#玩家物理绑定)，待求模板由首个[合格主推进](overview.md#时间推进与观察)解析为私有资产；全局关停撤启用期换新身份；世界 LOD 仅限世界槽，独立来源全频。维度/传送变化立即失效旧样本（[取值与清理](overview.md#时间推进与观察)）：

| 单槽条件（自上而下） | 动作 |
|---|---|
| 关闭/`SUSPENDED` / 同帧已处理 / 长跳插值 | 撤增量延落点 / 复用 / `HOLD` 校验骨等落点（模板不建世界） |
| 首帧、恢复、换维、传送落点、大跳变 | `RESET` 零速复位换新身份（无合格姿态等主推进或落点补采） |
| 半频沿用 / 非正时间差 / 其余 | 沿用 / `REUSE` 校验骨沿用 / `ADVANCE` 推进一次 |

初值非法或组装失败停用全安装物理（合法初值轮取消等下次主推进）；逐样本非法或 `INVALID_INPUT` 留配置、撤当次增量快照并在下次合法取样复位；建世界/求解故障永久停用该槽（开关/传送/重绑不复活）。[观察交回](../rendering/overview.md#穿戴物理调试叠加)清槽前留故障；拆装按 撤资格 → 还更新与绘制借用 → 清输出/监听/世界 → 关私有资产 → 还准备借用 释放（[原生世界](../native-runtime/overview.md#视觉物理资产与实体世界)）。

**失败与拒收**

#### 失败记忆与恢复

- 私有准备失败清候选；兼容激活失败已改共享态须结束旧使用（worker 标待结束，主线程收尾）。
- 普通 Extract 异常撤当次几何（required default 上抛）；表达式/组件异常逆序 `endEval` 并包 `INSTANCE_EXECUTION` 交主线程降级精确安装（玩家转 intrinsic，余归宿主）。
- 失败按精确请求与内容限本 owner 记忆（`reload` 清）；会话入 `intrinsic-default-only` 即撤普通安装资格（[模型会话](../model-management/sessions/overview.md)）。

### 执行权与任务交接

`VehicleTaskGroup` 串联单层载具-乘客依赖（首位留本地物理玩家），主线程领取未出队组合时就地跑载具与请求乘客、余入队；组装或接管期成员拒公共生命周期重入防自锁。

```mermaid
flowchart LR
    Submit["主线程提交组合"] --> Mount["载具求值并提取座位"]
    Mount --> Return["主线程可取回载具"]
    Mount --> Other["其余依赖玩家分别入队"]
    Mount --> First["原 worker 继续首位依赖玩家"]
    First --> Join["各玩家独立归还"]
    Other --> Join
```

**边界与权威**

`EntityExecutionLifecycle` 将单实体串行门禁绑到 `EntityExpressionRuntime`，私有态仅对唯一独占执行者开放（多 render context 串行）。主线程独占公共生命周期，worker 与同步回调（含接管至 `finally`）重入即拒。

**前置条件与输入**

归还前外部只读事实不阻塞（GUI 预留到归还独占 subject）；回调、换模或新借用后须重核资格。

**结果与保证**

交接归还执行权并建内存可见性、不延长资格；独立编译按[短期执行](molang-runtime.md#短期执行)复核。

**所有权与时序**

- **异步与接管**：主线程经原 `get` 收回（含 `finally`）；渲染线程按需等未出队任务可就地执行（至多一方领取，完后走原 `get`；帧末、reset、retire、命令与 GUI 不接管）；回退与续跑随结果交还，结束即弃。
- **帧内与 GUI**：每 `LevelRenderer.renderLevel` 每 owner 至多一项任务，汇合复核投影并还预算与 lease。`reserveGuiTask` 预留安装与求值，`GuiFrameTasks` 整批等待（含异常），读者全退后逐项 `complete`。

**失败与拒收**

独立拒收不留句柄；组合入队失败由提交方跑未派项并报错，主线程逐个收回。等待遇中断先交接再恢复标志（接管前中断不取消，任务中新中断不清除）。

**证据与依赖**

线程与生命周期缺口见[动画问题](../../status/known-issues/animation.md)。

## 设计取舍

- **按 owner 与任务交接执行权，不靠线程池推断**：杜绝单实体竞态，占用返 Busy，代价是读取须等原任务交接。
- **兼容换纹理原位保执行态**：免无谓重建；因激活改共享态，构造失败丢候选、激活失败结束当前使用。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `AnimatableEntity` | 实体身份、角色接入、生命周期与终结 |
| `EntityAnimation` / `EntityRenderOutputs` | 主时间线、样本草稿与分槽输出借用 |
| `EntityModelBinding` / `EntityExecutionLifecycle` | 安装发布、失败记忆、串行门禁与 GUI 许可 |
| `AnimationSession` / `ResourceHolder` | 私有态与可替换目标 lease |
| `WorldEntityUpdates` / `FrameInstallation` | 世界派发归还、载具组合与帧内候选交付 |
| `AnimationParallelTicker` | 弱登记异步 owner、强引用覆盖与失活退休 |

验证：[动画问题](../../status/known-issues/animation.md) · [模型问题](../../status/known-issues/model-management.md)。
