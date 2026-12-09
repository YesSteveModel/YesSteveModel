# 实体模型使用与生命周期

上级契约：[动画](overview.md#seam-contract)。

## 职责与边界

实体生命周期根协调模型指派、完整安装、求值调度与同步借用；[客户端资源](../model-management/client-resources/overview.md)仅交付 Ready 状态与独立 lease，不替实体发布私有状态。

## Seam Contract

| 消费者问题 | 契约 |
|---|---|
| 当前指派、Ready 候选、完整安装及其使用何时成立或结束？ | [模型使用与完整安装](#模型使用与完整安装) |
| 调度方何时交出或收回私有更新态，GUI 许可允许什么？ | [执行权与任务交接](#执行权与任务交接) |

### 共同规则

适用范围：[模型使用与完整安装](#模型使用与完整安装)和[执行权与任务交接](#执行权与任务交接)。

- 只读资产与 `AnimationStore` 跨实体共享，退休见[客户端资源](../model-management/client-resources/overview.md#动画资源所有权与退休)；多输出槽仅隔离 Extract 结果。展示实体缓存与模型卡预览池独立，见[客户端展示](../client-presentation/overview.md)。
- 单实体独占执行权仅覆盖本 owner 私有状态，不冻结实时 `Entity`/`level`/`Minecraft` 或可选模组 provider。
- **严重错误优先级**：公开等待先接回任务再交付投影；普通异常不得遮蔽 `ThreadDeath` 或非 OOM `VirtualMachineError`（投影与退休回调同抛普通异常时以退休回调为主）。本地 sink/手臂投影抛严重错误时停止同批后续载荷并保留已应用效果，帧收尾仍归还其他已接纳工作；见[失败边界](../../product-decisions/decisions/failure-isolation.md#bcordinary-failure-keeps-game-running)。

### 模型使用与完整安装

**边界与权威**

#### 对象寿命与模型使用

每次显式选择/重选/清空建立独立操作身份（同模型新操作不复用旧安装；兼容换纹理保留原操作身份）。`AnimatableEntity` 只存两项源事实：当前选中 target 与操作身份、生效 usage 与独立 lease/runtime，其余关系均由此派生。

| Owner 用途 | 上级生命周期 | 私有状态与结束 |
|---|---|---|
| 世界玩家/投射物/载具 | Entity capability / provider（当前 level） | controller、组件、实例、Roaming、输出与 lease；宿主失活/卸载结束 |
| GUI 卡片/预览/生成 | 所属页面或单次 preview | 独立 owner 与 `FakePlayer`；页面/操作/世界结束时退休 |
| 第一人称手臂与背景 | `FirstPersonArmBinding`（配对 LocalPlayer 本体） | 独立动画态、lease 与三输出槽；配对终止释放，见[渲染](../rendering/overview.md) |

**前置条件与输入**

#### 候选与兼容条件

当前使用由两部分在同独占窗口内同步发布：`AnimationSession`（私有执行态：store 借用、runtime、组件、processor、模型与时间线，实体根独占关闭权）与 `ResourceHolder`（可替换 target、独立 lease、resolver、view 与 failure gate，更换不转移 session 关闭权）。

有物理资产的世界玩家安装由 `AnimationSession` 持有 `PlayerPhysicsSession`。它在首个主样本中借用已安装资产建立实体独占的 native world。兼容换纹理只交还旧目标的绘制结果，保留同一物理会话及其完成样本。真正结束安装时先撤销样本资格，原生世界在已接纳的任务交回、最外层绘制借用结束后释放。

穿戴调试的选择随一次安装。切换或关闭时，客户端主线程先撤销旧选择，再通过原任务交接拿回世界的执行权并解绑监听器。安装退役由同一世界的关闭路径解绑。派发时冻结选择身份，新的选择只接收本次选择下完成的采样。暂停时开启可以读出最近一次有效完成姿态，接触要等该选择下首个成功正时间步。[调试呈现](../rendering/overview.md#视觉物理增量与绘制借用)

世界本体主线程固定 request、精确内容、bake profile、真实 subject 与操作身份，将独立 Ready lease 交同次求值执行者（首次允许 mutable，后续用每帧首个 immutable 机会并受限频）。GUI 主线程取独立 lease 并预留 `GuiTask`，后台经 `GuiExecution.install` 消费（绕开公共指派与协调器回报）。

**兼容纹理替换**：经 `ModelRenderTarget.isStateCompatible()` 及实体根复核（内容/角色/target/profile/binding/purpose/准备结果/store 对象身份全一致，旧安装健康、同操作、同 owner、无绘制借用）后激活：先撤旧输出 → 显式 target 通知组件 → 一次性刷新 resolver/view/failure gate → 提交新绑定并撤旧绑定。世界暂停期间，正文每帧仍可检查同模型、同 target 的待换纹理是否已 Ready，使替换能在宿主 tick 停止时完成。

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

LocalPlayer 入世界即获常驻 intrinsic 独立 FULL lease；远端玩家在目标与 Roaming 归属首个有效指派后启用调度（[远端等待](../network/player-state.md#远端安装等待与消费)）。连续请求 A→B→C 时合法 A 可 Retained，迟到 B 仅关自身候选。受连接许可约束的安装按实际安装与请求双 ID 登记，任一拒绝即标记退役（下次绘制借用前结束）。`EntityModelBinding` 缓存派生关系（不持 lease），仅关键身份或请求 content 变化时失效。GUI 以 Matching 判 3D 有效。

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

候选构造期查询只见完整旧安装或 Unbound，拒绝重入切模/reset/retire/求值；绘制回调异常不回滚已发布安装。兼容换纹理原位保留全部执行态与游标；换 store 重建模型域，仅承接同主体位置历史。

#### 查询与借用

事实查询与能力查询（`canAcceptPlayback`/`canEvaluate`/`canPrepare`/`canConsume` 及即时 `BlockReason`）纯只读、无副作用；外部 hook 返回后须重查。已标记退役的世界安装于下次正常绘制借用前结束（玩家转 intrinsic，载具/投射物归宿主）。

**所有权与时序**

#### 安装接纳与 Busy

激活时逐项复核捕获的操作、主体、用途、binding 与内容，防迟到覆盖。`tryInstallation()` 遇待交接任务（含已完成未 `get`）、绘制借用或候选窗口占用直接返回 Busy（调用方保留 lease）。资源交付与归还排入 `FrameEffects`，读者全交还后发布。

#### 暂停、reset 与 retire

| 事件 | 当前使用 | 后续资格 |
|---|---|---|
| body 屏蔽绘制 / 玩家禁用显示 | 保 producer 推进 / 放弃当次绘制、留安装与 demand | 绘制许可独立恢复 |
| 载具或投射物类别禁用 | 结束替换与需求，归还宿主 | 留指派，解除后重建需求 |
| `reset` / `reload`（`final`） | 结束当前使用 | 留指派与请求；`reset` 留失败记忆，`reload` 清本 owner 记忆 |
| `retire`（`final`） / 宿主失活 | 撤指派并结束使用（ticker 移弱登记并触发 `retire`） | 永久终结，幂等不复活 |

`AnimationParallelTicker` 按 owner 类型弱登记载具及其余实体，调度时强引用覆盖任务与最终投影交接。上下车只改变乘客的取样对象。宿主离场或 removed 时移除弱登记并 `retire`。终结先等 `Future.get`/`GuiTask.join`（遇中断先等完再恢复），接纳最终投影后调 `onModelEnded()`；同步绘制回调内触发结束立即撤消费资格，物理释放延至最外层借用退出。`clearInstalledRuntime` 固定三步：① 清 session 内模型/controller/组件/队列/handler/context/待交付 sync/transient 引用 → ② `EntityExpressionRuntime` 关实例并归还执行借用 → ③ 清绑定资源与 lease（单步失败不跳后续）。[JVM 进程退出](../runtime/overview.md#jvm-进程退出)直接放弃资源。

#### 完成样本的发布与结束

`SubjectSampleAccess` 挂在 `Entity` 上存不可变纯值，唯一发布者为构造时固定的 canonical world body（GUI/第一人称/独立入口/投射物 wrapper 不发布也不清空）。仅主轮求值、`endEval` 与清理全成功且原安装有效时原子发布（循环截断、深度终止、逻辑后 Extract 失败不撤回）。沿用 `EntityExecutionLifecycle` 交接偏序：换模 `clearInstalledRuntime` 保留完成槽，真正结束 `clearEndedUse` 清空槽并拒迟到发布。

#### 世界玩家视觉物理

主线程在物理玩家交出执行权前冻结插值位置和刚性模型根。求解的世界根包含宿主 renderer 偏移、dispatcher 乘客平移和 replacement 局部变换。乘客取回对应载具的本帧任务后读取仍可呈现的安装的俯仰与滚转。只有匹配当前请求的载具安装启用座位偏移，等待新模型时可继续呈现保留安装的倾斜。该世界渲染调用内，dispatcher 使用采样的平移，replacement 应用局部变换。与当前载具及安装资格一致时，正文、阴影、限频复用和长跳纯动画共用该乘客姿态。worker 只读传入的值。`widthScale` 和 `heightScale` 属于显示层，由绘制同时应用到模型与调试线框。

世界本体的 immutable 主求值与清理成功后，物理在同一个实体执行窗口读取这次纯动画骨姿态，再由 Extract 合成本次可用的物理增量。主线程在每帧并行派发前经 `PhysicsLodScheduler` 依据 `[physics]` 距离、最近玩家 Top-K 预算与相机后方宽限期分配 `FULL` / `REUSE_ONLY` / `SUSPENDED`（本地玩家与当前调试目标始终豁免）；`SUSPENDED` 跳过创建与步进并标记下次恢复复位，`REUSE_ONLY` 在无跳变或待复位时直接复用上帧完成样本。相邻有效主样本按宿主世界 tick 加插值进度计时。非正时间差复用上次完成样本，达到五个 tick 时复位，其余正时间差推进一次。物理仅在复位或推进时应用本次求值的显隐与骨缩放。限频跳过、mutable 后的姿态恢复、阴影及重复绘制沿用已完成的物理结果。

客户端接纳本地位置包或远端长跳时更新事件身份。旧样本立即失去绘制资格，即使 worker 尚未交回。远端仍在插值时保持纯动画。显式事件允许在限频或暂停期间补采一次世界本体姿态，以便在落点复位。补采复用主求值的骨骼路径，已提交的时间线动作只执行一次。首次安装、跨维、非法输入恢复及相邻主样本位移至少 16 方块时，同样从零速复位开始。

不可用的初始世界和求解故障将本安装停用至重建。主样本即使准备复用，也先校验输入。遇到 `INVALID_INPUT` 时撤销当前样本、保留 `lastInvalidInput` 供日志与调试 HUD 展示，当帧使用纯动画。下一合法主样本零速复位并清空诊断，远端长跳仍在插值时则等到落点。前述每类运行期故障在同一安装最多记一次。[骨输入与结果交付](../native-runtime/overview.md#视觉物理资产与实体世界)

**失败与拒收**

#### 失败记忆与恢复

- **私有准备失败**：只清候选；世界确定失败按类型结束暂留。
- **兼容激活失败**：已改共享 holder 无法回滚，结束旧使用并记候选失败（worker 仅标待结束，主线程收尾）。
- **普通 Extract 异常**：仅撤当次几何输出，保留已提交逻辑轮与 holder；required default 异常上抛。
- **普通表达式/组件失败**：`DeclarationComponentScope` 对成功 `beginEval` 前缀逆序 `endEval`；普通异常包装 `INSTANCE_EXECUTION` 交主线程由 binding owner 结束精确安装（玩家转 intrinsic，载具/投射物归宿主）。
- 失败按精确请求与内容记忆且仅约束本 owner（内容变重评，`reload` 清）。会话入 `intrinsic-default-only` 后普通安装立失资格，见[模型会话](../model-management/sessions/overview.md)。

### 执行权与任务交接

**边界与权威**

`EntityExecutionLifecycle` 将单实体串行门禁绑定到 `EntityExpressionRuntime`，确保单 owner 私有更新态仅对唯一独占执行者开放（多 render context 亦串行）。主线程独占公共生命周期入口，worker 与同步回调（含主线程接管排队任务至 `finally` 结束）重入即拒。

**前置条件与输入**

`get`/`join` 完成前外部只读调度事实、不读私有更新态（不隐式阻塞）。世界主线程可在交接前读固定 subject 引用；GUI 从 `reserveGuiTask` 到 `join` 独占私有 subject 输入。

**结果与保证**

交接归还执行权并建内存可见性，不延长资格；独立编译任务可跨任务存活并按[短期执行](molang-runtime.md#短期执行)复核接纳。

**所有权与时序**

- **普通异步任务与按需接管**：主线程经原 `get` 收回更新态（覆盖完整 `finally`）。渲染线程按需等待时，若任务仍在队列未被 worker 领取可直接领取并在主线程执行（至多一方领取，不改参数/许可/失败归属，完后仍走原 `get`）；帧末交接、reset、retire、命令与 GUI 不接管。
- **帧内派发与汇合**：每次 `LevelRenderer.renderLevel` 每 owner 至多提交一项任务。载具先逐个提交，乘客取样可就地运行仍在排队的对应载具任务，已被领取的任务由原执行者完成。两种情况都通过原 `get` 接回 holder 并完成本实体回放。载具投影按帧首目标采集，全部任务汇合后再按实际安装复核并提交。同一收尾归还连接预算与共享 lease，处理许可登记。
- **GUI 许可**：`reserveGuiTask` 预留即封实例访问权（不靠 `ThreadLocal`），`run` 交唯一执行者，`reject` 立即归还；执行后仍须主线程 `join` 归还，仅开放该单实体内部安装与 CPU 求值。

**失败与拒收**

提交被拒不留句柄。等待遇中断先完成交接再恢复中断标志；接管排队任务前自带中断不作取消信号（跑完恢复），任务中新产生中断不清除。

**证据与依赖**

线程与生命周期缺口见[动画问题](../../status/known-issues/animation.md)。

## 设计取舍

- **按 owner 与任务交接执行权，不靠线程池身份推断**：杜绝单实体竞态，普通安装遇占用直接 Busy，代价是后续读取须等原任务交接。
- **兼容换纹理原位保留执行态**：免无谓重建；因激活 hook 改共享态，构造失败丢候选，激活后失败结束当前使用。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `AnimatableEntity` | 实体生命周期根、`final` 终结入口与 `AnimationSession` 唯一关闭权 |
| `EntityModelBinding` | 指派、操作身份、生效安装、派生关系缓存与失败记忆 |
| `EntityExecutionLifecycle` | 执行阶段、待交接任务、GUI 许可预留与串行门禁 |
| `AnimationSession` / `ResourceHolder` | 私有执行态容器与可替换 target/lease/resolver 载体 |
| `EntityModelDemand` / `WorldInstallationSchedule` | 用途与 Ready anchor、帧序号去重与世界安装机会 |
| `AnimationParallelTicker` | 弱引用登记异步 owner、任务强引用覆盖与失活退休 |

验证与缺口：[动画问题](../../status/known-issues/animation.md) · [模型问题](../../status/known-issues/model-management.md)。
