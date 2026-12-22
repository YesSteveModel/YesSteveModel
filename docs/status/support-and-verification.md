# 当前支持状态

下表汇总各子系统的当前支持度与主要缺口；精确版本与规范要求见[标准入口](../standards/README.md)，自动化与手工验证分层见[验证边界](../verification/policy.md#验证分层架构)。

| 能力 | 当前支持度 | 主要缺口与入口 |
|---|---|---|
| Asset Container / Model Schema | 已接入当前容器格式、Schema、规范身份、直接/zstd 存储与分层校验；不支持 ED25519 verification | 缺少跨实现可移植二进制 golden，Raw 转换存在包围盒偏差；见[格式问题](known-issues/format-and-schema.md) |
| 图像 Codec 与 Legacy 导入 | 解码支持 PNG/JPEG/WebP/AVIF/ZTX，编码支持 WebP/AVIF/ZTX（不支持 JPEG XL）；已接入 Legacy v1/v2/v3 单向导入 | `ZTX` 未冻结，跨平台编解码与 Legacy 远端/游戏内/听测未闭环；见[Codec 与平台](known-issues/format-and-schema.md#codec导入与平台) |
| 平台入口 | Windows（8+ x64）已完成运行验证；Windows 7 x64、GNU/Linux x64（x86-64-v1）、macOS arm64 与专用 Android arm64 均已接入产品入口 | 仅 Windows 端完成验证，Windows 7、GNU/Linux、macOS 与 Android 均暂未完成实机验证，其余架构与系统不可用；见[平台需求](../product-decisions/requirements/req-platform-availability.md#reqplatform-availability) |
| 网络协议与玩家状态 | 已接入 model session、强类型 publication、按需分发、管理补图、服务端按实体 tick 恢复同址指派、本人 producer 接续、数值 F32 roaming 与安装期交错回放 | 完整双端授权/版本不匹配/多人交错、消费中途退休及连接建立异常隔离未闭环；见[网络问题](known-issues/network.md)、[状态网络验证](../verification/player-state-network.md) |
| 运行时跟踪 | 客户端与当前逻辑服务端各自控制本端类别。客户端可按动画面板目标跟踪，日志窗可独立显示本端报告 | 客户端按包记录 NETWORK，服务端汇总，资产传输与状态同步可按对端玩家查看。高频活动保留总数和有限样例。见[调试反馈](../product-decisions/requirements/req-create-and-select-models.md#bcdebug-model-and-animation)、[跟踪归属与结算](../architecture/runtime/overview.md#跟踪归属与结算)、[资源诊断](../verification/resource-diagnostics.md) |
| 目录、共享存储与偏好 | 已接入不可变全局目录、短整数 ID 四池缓存、逐根 72 小时两池维护、有界文件读取与版本化 SQLite 偏好及 Local 同址选择恢复 | 跨平台文件系统与启动器、完整配置授权矩阵、超长路径及长期回收未闭环；见[目录存储与安装](known-issues/model-management.md#目录存储与安装)、[模型管理验证](../verification/model-management.md) |
| 客户端调度、预热与冷加载 | 已接入本地玩家隔离队列、OS 线程策略、启动模型一次性预热、内存 Ready 与可选持久化分离、一次图片解码交接与 OOM 边界隔离 | 固定内容整帧性能与尾延迟未达验收，真实 GL 大图与长期 RSS/VRAM 待验证；见[模型管理问题](known-issues/model-management.md)、[启动预热验证](../verification/model-management.md#启动模型一次性预热) |
| Java 动画与默认模型双角色 | 已接入 Controller、强类型 AOT、统一 `AnimationStore`、实体显式交接、世界帧内安装与按实体类别降级，以及默认源双角色（intrinsic + 普通 builtin） | 骨骼快照初始化存在已知缺陷。live 查询并发安全和多人严格模式的独立观察待验证。等量 Forge 对照发现模型服务 tick 尾下降、稳态世界帧尾上升，性能验收待裁决。见[动画问题](known-issues/animation.md)、[实体所有权验证](../verification/entity-animation-ownership.md) |
| 物理创作与配置应用 | [作者指南](../snapshot-release-notes/physics-guide.md)覆盖多根链、负载、绑定锚点、命名碰撞组及随动角限。安装初值跨展示来源复用。轮盘确认后完整重选，Forge 已观察到本人和已有观察者同值重装 | 兼容换肤保留原初值。新观察者可先采用新值，超过字典上限的配置重选后仍可能不同。[验证边界](../verification/entity-animation-ownership.md#安装和录制) |
| 穿戴录制与离线分析 | [命令和读数](../snapshot-release-notes/physics-recording.md)覆盖单目标、单次安装。可离线比较碰撞代理、衣片方向和两骨测点 | 调试选择会改变远端采样频率。积压可提前结束，先检查停止原因。文件不含可见网格，不能据此直接判定穿模 |
| 第三人称玩家视觉物理 | 高级定义与 raw 简单链支持按声明求值的 Molang 参数，沿用常量输入、实体独占求解、整支停用和均匀骨缩放。raw 和独立 M2 支持反向端点区间往返，精确反向的发布位姿与速度有限。玩家可通过正文线框和 HUD 检查一个目标安装的刚体、关节与最近成功步的接触。Forge 实载核对传送、换装复显及单目标调试，JNI 核对故障安装隔离。1.20.1 / Forge 47.4.3 配 Oculus 1.7.0 和 BSL v10.0 HIGH 的单玩家观察覆盖共享阴影、独立小人与阴影、背包四路同帧采样及乘船时两次背包摆姿。八片裙的四条 Blender 并排复录与已接受画面逐帧一致 | 强急停与转身时，横向关节可短时越角或超出平移窗。原强顶压的冲突侧片保留局部重叠，持压可出现孤立横向越角。独立阴影的头部投影和多人同屏帧耗仍需实测，主循环预算待人工判断。[姿态与物理验证](../verification/entity-animation-ownership.md#玩家姿态与物理) · [资产校验](../standards/model-schema/assets-and-validation.md) · [实体时间线](../architecture/animation/entity-lifecycle.md) · [单玩家物理调试](../architecture/rendering/overview.md#穿戴物理调试叠加) |
| Molang 引擎与 GUI 解释 | 已接入 AST-only AOT、共享编译分析、主体引用箭头与 GUI 绑定求值树解释路径 | 真实游戏帧期净收益、完整模型/动画矩阵与可选模组线程边界尚未证实；见[Molang 与 GUI](known-issues/animation.md#gui-与模型冷准备)、[编译基准](../verification/animation-bake-benchmark.md)、[声明验证](../verification/molang-declarations.md) |
| 模型声音与 PCM 缓存 | 已接入 Opus 解码续接、前缀/完整分段保留缓存、预算与播放终态管理 | 真实 Forge/OpenAL 下的可听延迟、once-only、设备容量与第三方后端未验收；见[音频缓存验证](../verification/audio-prefix-cache.md)、[动画问题](known-issues/animation.md#联动与验证) |
| 世界模型特效与后处理 | [创作指南与示例](../snapshot-release-notes/vfx-guide.md)覆盖几何叠加、发光、折射、五类世界预设与本机合成。Windows Radeon 780M 上在原版 Fancy、Fabulous 和 Oculus 1.8.0 加 Complementary Reimagined 中观察过玩家与箭、多人轮廓、本机掩码重建、加权与共享回写、手部前后合成。多人使用客户端创建的玩家，箭由集成服生成。独立 GL 目标核过分色、样式耗尽、同深写入和墙后遮挡 | 尚缺真服多人联验。四平台构建只在 Windows 实际加载。关闭特效仍有准备成本，首次显示延迟、异常退出与非并行驱动等[验证缺口](known-issues/rendering.md#世界特效)见专题。开发构建可用[渲染观测](../development/render-trace.md)复核提交与耗时 |
| Native CPU Renderer 与第一人称 | 已接入 bake/extract/render、SIMD 并行顶点生成、标准与 Superb Warfare 手部局部输出及 GUI 交接取景 | MSVC 构建失败，GUI 卡片构图与部分附着层未闭环，完整视觉与性能验收待补齐；见[渲染问题](known-issues/rendering.md) |
| 可选扩展与模组联动 | 已接入类级资格检查、事件 handler 准备与部分战斗/装备适配器 | 事件总线回滚失败边界与完整 Forge 启动扫描未闭环，`RegisterRenderStateModifierEvent` 未接通；见[接入问题](known-issues/integration.md) |
| 独立 Backend / 外部模型源 / GPU Renderer | 尚未实现 | 当前不在快照版交付范围内 |
