# 渲染已知问题

正常渲染语义见[渲染架构](../../architecture/rendering/overview.md)。

## 视觉与接入

- **未实现范围**：骨骼附着点渲染层目前仅接入右手持物；副手、头部、鞘翅、肩部与背包尚未完整接入。
- **已知局限**：透明面排序仅限单次模型绘制，Iris shadow pass 不排序，跨实体/跨模型/跨 draw call 顺序由上层决定；PBR 效果依赖 Iris、shader pack 与配套纹理，已烘培 tangent 不保证跨光影画面一致。
- **未验证缺口**：命名骨骼发光在真实游戏与 Iris/shader 下的表现（见[命名初值与动态覆盖](../../standards/model-schema/assets-and-validation.md#geometry)）；Superb Warfare（仅局部观测过 0.8.7.1）的完整持枪动作/武器状态及移除该模组后的标准入口回退。

## 世界特效

- [设备清理](../../architecture/rendering/effects-gl-state.md#设备与附件)依赖宿主恢复同一 GLFW 窗口和能力表。外部宿主若不再交回原配对、丢失原表或同时暂离超过 8 个仍有待清理名称的配对，部分对象可能保留至上下文或共享组退出。跨销毁复用整对身份的宿主不受支持。

- [多人轮廓](../../architecture/rendering/effects-pipeline.md#多人轮廓)只检查源和落点深度。细栏杆挡住自身像素，另一侧较远背景可能仍有外沿。本机掩码与轮廓源均按当前深度比较，不向相机偏移。未写深度的前景薄片可能露出后方组色，极细发束与交角处的内沿方向可能抵消。多人样式编号按当前视图分配，超过 255 份的后续实例跳过。

- [几何叠加与本机合成](../../architecture/rendering/effects-pipeline.md)使用世界合成后的颜色。无光影包的 Fabulous 会从[透明地形目标](../../architecture/rendering/effects-gl-state.md#设备与附件)读取实体与地形深度。它不能表示所有透明层的先后关系。光影的 TAA 抖动、水下形变或手部投影可能让深度重建与轮廓局部错位。加权透明只合成参与的特效，不能把已经画好的头发或水面插回层间。近等深高 Alpha 层会串色，极多薄层换序也可能出现可见舍入差。
- FULL 目标首次发布要等静态程序和图像准备，关闭特效也有加载和驻留成本。重载或上下文更替时，已发布目标的正文可继续显示，特效在该目标重建期间暂停。设备拒绝某个程序或图像时，依赖它的路径仍会缺失。无头校验和非有限值处理不能隔离有限极端色、作者计算量或驱动超时。参数的 CONTEXT 权限阻止动作，仍可能写变量、Roaming 或推进共享随机序列，不宜把动画必需的状态写入放在特效条件或参数中。
- [区域缓存](../../architecture/model-management/storage/derived-artifacts.md#特效阶段源码)只省去源代码组装。读取轻量程序可能比重新组装慢，新上下文仍需驱动编译。[准备额度](../../architecture/rendering/overview.md#特效设备服务)按启动批次或外帧计算，单次驱动调用或大图上传仍可能拖长一帧。
- Oculus 1.8.0 加 Complementary Reimagined 时，在普通手部入口强制嵌套一次缩放世界绘制，子视图和随后主视图可能持续黑屏。未接入特效的基线也能复现，开启特效后仍可能在黑底上看到叠加层。正常视角的观察不覆盖这一重入场景。
- 正常启动与冷准备的验证尚未覆盖全部失败和退出路径。普通面与壳同时存在时，仍缺实际设备只拒绝其中一个必需程序的整项降级验证。并行编译设备上的等待帧数不能预测同步驱动下模型首次显示的等待时间或单帧停顿。仍缺同时不提供 ARB 和 KHR 并行编译扩展的实机、仅有八个片元纹理单元时的组合降级，以及跨驱动长时间切模、重载和换维度的实际驻留峰值。
- [开发采集](../../development/render-trace.md)在 Radeon 780M 上遇到过宿主已绑定查询结果缓冲时首个时间值异常。该次 GPU 记录失效，解除绑定后另开会话可恢复。缺样时仍可查 CPU 提交，无法从中推断 GPU 执行时间。

## GUI 取景

- **已知缺陷与局限**：目录卡片、纹理卡片和生成预览使用固定锚点与缩放。具有较大根变换、偏移舞台或外伸道具的模型可能超出视口。[展示实现](../../architecture/client-presentation/overview.md)
- **未验证缺口**：悬停/聚焦往返、完整图源与动画矩阵、GL 物理删除、输入等价性与整帧成本（见[模型列表宿主](../../tools/benchmark/README.md#模型列表真实宿主)与[动画问题](animation.md#gui-与模型冷准备)）。

## 正确性与失败处理

- **明文模型镜像误判**。正尺寸六面块仅在骨骼上开启 `mirror` 时，左右面互换后法线可能朝内。逐面 UV 在块上开启 `mirror` 时，上下面也可能出现同样的问题。烘焙会把整块判为反向，即使关闭 `force_culling`，半透明块也会进入剔除分区。
- **零厚度块**。烘焙只按面数判断完整性。Box UV 或逐面 UV 写出六个面时，即使某一轴长度为零，开启 `force_culling` 也会剔除。需要双面显示时，可在逐面 UV 中省略退化的侧面。
- **已知缺陷**：`BakeModelOptions.force_translucent` 可能改变骨骼渲染分区却未同步调整透明深度准备条件（Java 主路径暂未启用，启用前需修复并补排序验证）。
- **已知局限**：序列化 baked 缓存载荷不自证当前机器 SIMD 能力匹配，读取时不复核几何浮点有限性与语义域；bake 对极端有限输入派生的法线/tangent 缺少完整结果域校验；native 仅检查 position 与 normal 矩阵有限性，不校验两者几何匹配；native 失败不自动切换输出路径，消费方抛异常不承诺回滚（见[顶点输出](../../architecture/rendering/overview.md#顶点输出与宿主接管)）。
- **未验证缺口**：`NativeModelState` cube-info Java view 改为直返 native 数组后的首次非空获取与扩容运行回归。

## 重复消费与第一人称

- **已知缺陷**：隔离复验中曾出现 resource-pack reload 未在观察窗口内完成，根因尚未定位。
- **未验证缺口**：标准与 Superb Warfare 手部及初始背景在动态场景下的逐顶点/法线对照、完整资源准入、真实 reload/断连、玩家与 capability 替换、视角晃动/完整动作/禁用恢复/换模与 PBR 视觉；Native 提取成本缺少修复后的有效配对对照，局部关闭观察不证明全进程无泄漏（入口见[性能入口](../../tools/benchmark/README.md)与[帧路径成本](../../tools/benchmark/README.md#帧路径契约成本)）。

## 并发与性能

- **当前实现约束**：`ParallelExecutor`、translucent scratch、fallback 与共享 matrix scratch 当前按全局串行使用、不可重入，同一原地输出槽的 Extract/Render/换模/释放需串行执行（见[帧执行](../../architecture/rendering/overview.md#资源与状态)）。
- **已知性能局限**：并行调度按不可拆分的 `CubeGroup` 数量切分，未按四边形数、PBR 或面剔除成本加权，复杂模型可能存在尾部负载不均；固定偏移要求按最大可见容量预留缓冲并清零空槽。

## 扩展接线

- **未实现范围**：`RegisterRenderStateModifierEvent` 与 `RenderStateModifier.apply()` 目前仅有接口与容器声明，生产路径尚未发布事件或调用 modifier（`@ParallelInvoke("entity")` 不代表已接通；见[接入事件表面](../../architecture/integration/overview.md#宿主输入与绘制借用)）。

## 待验证场景

完整游戏、跨平台与用户视觉验收尚未闭环：实机仍需覆盖同帧多 pass、背包与纸娃娃可变输出、第一人称 `irisShadow`、模型热切换、降级回退、透明与 PBR、非均匀缩放及各 locator 附着层（核对 locator 与当前 native 姿态一致、旧 Java view 不越界）；Direct 与 fallback 路径的视觉等价性需在 Vanilla、Iris 与 Blockbench 间对照确认。
