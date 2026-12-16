# Molang 声明集成验证

本页记录 Molang 声明打包矩阵、运行时/解释器回归、Provider 审计与成本测量的可执行入口；语义规则见[声明规则](../architecture/animation/molang-declarations.md)与[GUI 解释规则](../architecture/animation/molang-interpreter.md)，实机缺口见[动画问题](../status/known-issues/animation.md)。

## 发布打包与语义矩阵

以下命令在项目根目录执行，均在独立 JVM 中校验真实打包/重定位制品与冷暖加载契约：

```powershell
.\gradlew.bat processorTest verifyBuiltinModelIndex verifyExpressionRuntimeBundle verifyExpressionArtifactWarmLoad verifyPackagedExpressionArtifactWarmLoad verifyRequiredDefaultResidency
.\gradlew.bat verifyPackagedDeclarationMatrix verifyPackagedCallableComposition verifyExpressionSemanticMatrix verifyMolangArrowSemanticMatrix verifyWeddingControllerWarmLoad
```

| 任务 | 覆盖范围 | 产物目录 |
|---|---|---|
| `verifyPackagedDeclarationMatrix` | 仅以发布 JAR 作 `annotationProcessor`，独立 JVM 覆盖真实缺依赖、版本范围、冲突、迟到提交、12 种声明签名与类加载隔离 | `build/verification/declaration-matrix/run-*` |
| `verifyPackagedCallableComposition` | 独立扩展 JAR 中状态组件与静态 ACTION 合并到同 namespace、冷暖复用及跨 mod 冲突拒载 | `build/verification/callable-composition/run-*` |
| `verifyExpressionSemanticMatrix` | direct/fallback 冷启动与磁盘暖加载、旧 ABI 拒用及声明身份变更隔离 | `build/verification/expression-semantic-matrix` |
| `verifyMolangArrowSemanticMatrix` | 普通 classpath 与重定位发布 JAR 下的箭头语义、容量边界与冷暖加载一致 | `build/verification/arrow-semantic-matrix` |
| `verifyExpressionRuntimeBundle` / `verifyExpressionArtifactWarmLoad` | 依赖解析、relocation、provider linkage 与跨 JVM 冷暖加载及旧 ABI 拒用 | Gradle 测试报告 |
| `verifyExpressionArtifactWarmLoad` / `verifyPackagedExpressionArtifactWarmLoad` | 普通类路径与重定位包独立运行同一脚本结构体夹具，检查首次创建、函数传递、临时读写、失败隔离与新进程暖命中 | `build/verification/packaged-script-struct` 与两项任务的 `SCRIPT_STRUCT_OK` |
| `verifyBuiltinModelIndex` / `verifyRequiredDefaultResidency` / `verifyWeddingControllerWarmLoad` | 内置模型完整物化（零 replacement）、内置默认 FULL 驻留复用、花嫁酒狐控制器冷暖分支对照 | Gradle 测试报告 |

`ScriptStructFixture` 从两个实体安装分别观察有值零、缺字段、空快照和整槽清空，用 WATCH 与 EXECUTE 的实参写入验证许可。对布局扩展请求，前置合法写也不能发生。打包进程以游戏接口替身运行发布包中的表达式模块，普通类路径使用受控主体。两者均不覆盖实际游戏世界、控制器切换和最终骨骼混合。

引擎依赖变更时，先核对实际装载的引擎、后端及源码收据，再在普通类路径和发布包各自的命名空间内保留各代缓存。按当前完整输入冷建，用独立进程验证新件暖命中，并复核旧缓存字节。分别直送旧缓存包头和旧引擎载荷，覆盖宿主查找身份与引擎准入。

涉及控制流时，冷编和独立暖载都核对实际路线、冻结字段、调用版本和短期 VALUE 类型。用同一表达式的直接结果与经函数返回对照，确认前缀只执行一次。用不同主体和动作窗口分别核对拒绝时跳过的实参，以及相容时保留的效果。短期静态拒绝前置一个合法写来检查整次请求无效果。

同一递归调用点的目标冲突与写入反复翻转分别复验两种策略。持久恢复用冷编和独立磁盘暖载检查来源警告、健康语句、撤回字段的拒写和恢复后版本的独立导入。同参个数的健康签名须实际调用，检查值与效果。严格策略在引擎冷编入口检查错误位置和零发布。用无关字段写对照纯标量递归，用不受限下标对照有限多位取参，分别检查选中值、前缀和 WATCH／EXECUTE 的冻结写权限。直接遍历推导实参向量的零供参语义由引擎声明夹具覆盖。

撤回整值复制后，分别用会收窄签名和保持签名的输入核对警告位置，并计次观察健康版本的后缀效果。取参用直接选择、原样转发、前端输出为相邻根的局部中转与开放动态下标对照，冷建和独立暖载都以新实例的实际写入核对权限。复合下标和闭合函数返回的拒绝样本同时包含健康程序，核对原取参位置、生成前终止、关库重开后仍无表达式缓存，以及两个动作许可均无法从该单元取得安装授权。

## L1 运行时与解释器回归

以下纯 L1 单测默认随 `./gradlew test` 运行，无需 `YSM_FIRST_PERSON_FIXTURES`（原依赖 `Unsafe`/伪 `Minecraft` 宿主的集成套件已退役，真机边界改由 L3 覆盖）：

```powershell
# 组件作用域、声明投影与队列/watch
.\gradlew.bat test --tests '*ComponentScopeTest' --tests '*DefaultDeclarationProjectionTest' --tests '*RenderTargetStateIdentityTest' --tests '*ExpressionArtifactPipelineTest'

# 准备复用、源准备与 Roaming
.\gradlew.bat test --tests '*PreparedTargetCacheTest' --tests '*AnimationStoreTest' --tests '*ClientModelBootstrapTest' --tests '*SetIsolationCalibrationTest' --tests '*ModelProgramInventoryTest' --tests '*ModelProgramPreparationTest' --tests '*DefaultAnimationInputTest' --tests '*RuntimeRoamingOwnershipTest' --tests '*QualifiedStateReportTest' --tests '*ExpressionBindingTest'

# GUI 解释与统一 store 驻留
.\gradlew.bat test --tests '*EntityInterpreterRuntimeTest' --tests '*InterpretedRoamingStateTest' --tests '*GuiPlayerAnimationCacheTest' --tests '*GuiInterpreterResidencyTest'

# 主体引用与箭头
.\gradlew.bat test --tests '*SubjectArrowIntegrationTest' --tests '*MolangFrontendTest' --tests '*HostSemanticContractTest' --tests '*ClientConnectionProtocolTest'
```

- **验证边界**：上述回归使用受控 subject、效果接收器与测试接缝，不替代真实 Forge 世界中的可选模组运行时、多 pass once-only、声音设备播放或整帧性能验收；JVM 退出遵循[直接放弃策略](../architecture/runtime/overview.md#jvm-进程退出)，驻留与退休证据仅在运行期采集。

### 重置动作与物理来源

`ExpressionArtifactWarmProcessFixture` 把 `ysm.require_reset()` 放进初始化、表单读写和动作程序，独立进程核对声明缺失与暖载。结合 `ScriptStructFixture` 核对动作资格。另在 `verifyRenderTargetPreparation` 运行 `*ModelRenderTargetLoaderTest`，检查借入 MAIN、仅物理引用和手臂专属字段在同步字典边界上的归属。真实来源能否显示按钮和触发重选，仍按[宿主观察](entity-animation-ownership.md#l3-真机与宿主观察)验证。

## Provider 契约审计

- **覆盖与接纳测试**：`ProviderContractCoverageTest` 将已接纳的 JVM 成员与 `provider-contract-coverage.tsv` 逐项比对（新增、变更或取消接纳成员需同步该表）；`MolangDeclarationProcessorTest`、`MolangExtensionAdmissionTest`、`PureDeclarationOracleTest`、`MathIntrinsicBindingTest`、`DomainActionTest`、`SoundInstanceManagerTest`、`PublicCapabilitiesTest` 分别覆盖注解处理、扩展接纳、intrinsic 资格与动作/声音窗口。
- **开发期审计器**：`ProviderContractAudit`（及 `ProviderContractAuditTest`）位于 test source set，用于检查非有限浮点违约、禁止位置 null、发布后篡改与过期/跨线程借用，不插桩生产代码。

## 成本测量

- **微基准与探针**：`verifyMolangExecutionBenchmark` 与长期 JMH 覆盖标量执行（见[标量执行基准](../tools/benchmark/README.md#molang-标量执行)）；`verifyMolangPayloadAllocation` 计量 tail/record/效果载荷分配；`SubjectArrowCostBenchmark` 与 `ArrowCapacityCostProbe` 覆盖箭头 derive、样本冻结、网络投影及编译阶段峰值；全量默认编译基准见[动画编译性能基准](animation-bake-benchmark.md)。
- **验证边界**：各 heap pool 峰值、JMH 分配与 retained heap 分属不同维度，不可直接相加或外推为游戏帧率与长期 RSS；评估重访与退休需先确认旧 `AnimationStore` 达到 `CLOSED` 且 `uses=0`。

旧处理器动作扩展的元数据拒收、同名根主体类隔离和共享链接由 `MolangExtensionAdmissionTest` 与 `ExpressionBindingTest` 验证。内建收据的 `conversionWarnings` 保留转换来源与段内位置，`statementWarnings` 保留原程序语句位置，正常可选声明缺失单独统计。
