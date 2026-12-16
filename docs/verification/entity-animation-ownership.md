# 实体动画所有权验证

本页记录实体动画所有权的 L1 回归与 L3 宿主验证入口；执行交接与退出规则见[实体生命周期](../architecture/animation/entity-lifecycle.md)，缓存寿命见[解析缓存与播放寿命](../architecture/animation/controllers-and-playback.md#解析缓存与播放寿命)。

## L1 确定性回归

以下纯 L1 单测无需 `YSM_FIRST_PERSON_FIXTURES` 或伪宿主环境，默认随 `./gradlew test` 运行，也可定向执行：

```powershell
.\gradlew.bat test --tests '*EntityExecutionLifecycleTest' --tests '*EntityQueuedExecutionTest' --tests '*EntityModelBindingTest' --tests '*EntityRequestRelationTest' --tests '*ClientSharedFactWindowTest' --tests '*RuntimeRoamingOwnershipTest' --tests '*ExpressionArtifactPipelineTest' --tests '*AnimationStoreTest' --tests '*QualifiedStateReportTest' --tests '*ClientModelBootstrapTest.realDisconnectFollowsInlineAndGuiReadersAndKeepsRequiredResources'
```

- **覆盖范围**：实体执行生命周期与退休、排队交接、模型绑定与失败归约、请求关系、共享事实窗口、Roaming 所有权、表达式编译管线、统一 `AnimationStore` 寿命及真实服务断连收尾。
- **投影与清退回归**。用预建的 `InternalError`、`ThreadDeath` 和普通异常核对本地与手臂交付的中止、此前写入与下一窗口的投影。生命周期测试还检查 worker 退出、投影与关闭的先后，以及清退后任务和执行借用的状态。
- **验证边界**：原依赖 `Unsafe`/自定义字节码 `ClassLoader` 伪造 `Minecraft` 宿主的集成套件已按[验证分层架构](policy.md#验证分层架构)退役；L1 测试使用受控输入，不证明 Minecraft 渲染线程交接或第三方模组线程安全。

### 玩家姿态与物理

使用[配套原生库](../build.md#开发环境运行)复核三处交接。准备专项另有启动条件，单跑默认任务中被跳过的用例不算覆盖。

```powershell
.\gradlew.bat test --tests '*PlayerPoseSourceTest' --tests '*PlayerPosesIntegrationTest' --tests '*PlayerPhysicsSessionIntegrationTest' --tests '*PhysicsLodSchedulerTest' --tests '*PhysicsDebugHudTest' --tests '*NativePhysicsWorldIntegrationTest'
.\gradlew.bat verifyRenderTargetPreparation --tests '*PhysicsProgramBindingTest' --tests '*PhysicsParameterIntegrationTest'
```

- `PhysicsProgramBindingTest` 与 `PhysicsParameterIntegrationTest` 对照 raw、独立制品及准备缓存，按有状态调用序列、首个错误之后未发生的调用和实际世界快照判定。无头权限用例保留函数效果与作用域，省去了两个内建函数的实体类型条件。真实主体准入与组件借用仍须在游戏内观察。
- `PlayerPhysicsSessionIntegrationTest` 区分时间复用、半频跳步、插值等待和落点复位。先撤样再观察同帧请求，核对无重试、无旧快照。另以容量故障区分世界停用与整个动画安装退役。
- `PlayerPosesIntegrationTest` 从已给定的主推进资格和姿态输入开始。插入两次不同背包摆姿，核对共享请求仍借同一份世界骨视图，背包提取更新且样本不变。对照独立来源、兼容纹理重绑与退役，分别断言输出和物理历史的有效期。

### 安装和录制

配套库下执行 `./gradlew verifyRenderTargetPreparation --tests '*Physics*'`。用 `PlayerPhysicsInstallationTest` 区分初值反序后整份停用、首次动态拒绝后另一来源复用初值和单世界故障。对照取消、交回延迟和退役，检查突发切换后无旧样本。用 `PhysicsObservationExtractTest` 核对同轮姿态，用 `PhysicsRecordingTest` 核对写出和回执。另用 `python -B -S tools/physics_recording/test_analyze.py` 验证离线分析的手造几何与时间序列。

## L3 真机与宿主观察

按[客户端帧流程](../architecture/client-frame.md)记录相机、实际 pass 顺序、主推进、求姿态、物理参数批次、求解、提取和提交。切换[两个展示开关](../standards/model-schema/manifest-and-identity.md)时保留同一动作和镜头。第一人称下应分别观察独立与共享阴影的头部投影和参数。在世界绘制后插入背包及两处小人，核对实际提交矩阵和重新借用的输出。调试只选中世界主会话，改选、暂停、切纹理及退役后分别核对线框与 HUD。

在本人和原观察者安装后修改 roaming，再让新观察者开始追踪。确认前对照各自的初值和动态量。确认后分别记录选择提交、新安装接管与首次有效物理样本，尤其检查数值不变的新观察者也重新开始。兼容换肤时录制应连续，完整重选时旧文件止于原安装。用同一测点和动作对照[穿戴录制](../snapshot-release-notes/physics-recording.md)、同轮提取和实际画面。代理重叠不能替代网格观察。

原 `verifyEntityPresentationForge` 自动化探针与专用 agent 已移除。真实 `renderLevel` 执行顺序（含正常与提前返回）、GUI 模型列表卡片渲染、实体退场与重连释放以及可选模组 hook（如 Immersive Melodies），改由 L3 `runServer` + `runClient` 手工与视觉验收覆盖。分页宿主参考[模型列表宿主](../tools/benchmark/README.md#模型列表真实宿主)，未闭合缺口见[动画已知问题](../status/known-issues/animation.md#context线程与生命周期)。

## 成本与引用

原依赖伪宿主夹具的 `EntityOwnershipBenchmark` 与 `EntityOwnershipMemoryProbe` 已退役。实体所有权相关的现行基准入口见[持续性能基建](../tools/benchmark/README.md#实体动画所有权)；受控 JMH 夹具结果仅适用于对应工作量，不外推为完整游戏 FPS 或 GPU 表现。
