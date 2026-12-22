# 当前 ABI 版本

项目维护五个全局 ABI。`AbiVersion` 是 Java 侧唯一的当前值定义；测试和文档直接引用对应字段，不另行抄录版本号或各分量。Native 侧在 `abi_version.h` 中维护相同值的 native ABI。版本迭代方式与兼容门禁见[维护规则](maintenance.md)。

## 五个全局 ABI

| `AbiVersion` 字段 | 覆盖范围 |
|---|---|
| `CACHE_GEOMETRY` | 几何烘焙语义、数据布局、私有 baked model Schema、几何缓存格式及身份编码 |
| `CACHE_ANIMATION` | 动画烘焙、表达式宿主与 linkage、effect、事件 lowering、共同声明资源、私有 baked asset 及动画缓存身份编码 |
| `CONTAINER` | 公开 Asset Container 的 header、chunk table 与存储封装 |
| `MODEL_SCHEMA` | 公开 `mixel/character` 模型 Schema |
| `NATIVE` | 全部 JNI 签名、共享内存布局、handle、初始化配置及[设备分类](../architecture/native-runtime/overview.md#设备配置默认)契约 |

`MODEL_SCHEMA` 不覆盖私有 baked Schema。几何和动画派生物分别以完整的 `CACHE_GEOMETRY`、`CACHE_ANIMATION` 作为 Bake 分区的 `cacheVersion`；物理文件路径只使用整数 ID，不编码版本号。Container 与公开 Schema 的规范见[标准入口](../standards/README.md)。

### 模型与动画派生物身份

开发期的 [模型特效](../standards/model-schema/assets-and-validation.md#模型特效)沿用当前 Schema 版本。未声明新字段的容器无需补写。raw 目录和归档（含旧 raw 包装）使用转换观察域 14，历史二进制归档使用 15。旧命中可能漏选发光旁图，或保留未经[纹理尺寸与编码检查](../standards/model-schema/assets-and-validation.md#模型纹理尺寸)的图像。换域只使转换重跑，模型身份仍取自声明或实际来源。

动画查找以 `ModelProgramInventory.LOWERING_ABI` 区分结构路径和角色语义。MAIN 加入本目标的完整有序效果定义、入口返回类型与动作权限，包含[预设主体和规范参数序](../standards/model-schema/assets-and-validation.md#内建表面预设)。相同位置改主体、参数类型、阶段、顺序或将程序换成常量均不能重用旧绑定。扩展声明和生成绑定继续由宿主指纹约束。设备开关和实例当前参数不参与编译身份。

### 几何派生物身份

冷烘焙、暖读与常驻几何共用 `ysm.geometry-<CACHE_GEOMETRY>.effects\0` 摘要域。原容器、资源名、基础图摘要与烘焙选项之外，身份覆盖当前皮肤是否有独立发光图，以及[烘焙前序骨表](../architecture/native-runtime/overview.md#特效几何与掩码)中的原下标、组号、基础隐藏和槽位 1 目标位。发光图像素不参与选面，换图由资源版本失效。若将来利用其像素裁剪几何，还需纳入对应图像摘要与采样规则。

[星芒](../architecture/rendering/overview.md#帧状态发布与借用)只引用骨姿态。点位不选面，偏移和骨槽映射不进入几何键。Java 与原生的完整 Extract 同步增加可空、按无符号前序索引递增的短数组，返回视图附一个 64 位字，低 32 位按数组槽标识有效骨。数组只借到本次调用返回，旧 JNI 签名无法混用。

开启轮廓的掩码提取在同一 JNI 元数据数组的包围盒之后附加八个 32 位字，按低位优先报告实写组。仅选组和样式变化不改变几何键。两端按新的数组长度成套部署。

开发期沿用全局版本。摘要域隔离旧键，原生头独立核验额外面布局和 SIMD 宽度。即使绕过缓存寻址，旧布局也不能作为新几何读取。JNI 注册表和 Java 声明成对配套部署，版本不匹配会在加载期直接拒绝。

### 特效阶段源码身份

[区域 Bake](../architecture/model-management/storage/derived-artifacts.md#特效阶段源码) 的 `SHADER_PROGRAM` 使用私有 `SHADER_SOURCE_CACHE_VERSION`，同时作为分区版本与制品 ABI。格式、预处理或身份编码不兼容时切换版本。修改模板或绑定契约时同步更新原生 `kShaderTemplateVersion` 和 `NativeShaderValidator.TEMPLATE_VERSION`，使清理端无需 GL 上下文即可判断过期分区。可见输入、尺寸查询和片元助手也受模板身份约束。该版本不参与模型交换与 JNI 加载门禁，联调时需配套部署两端。

## 保留的协议与环境描述

| 描述 | Java 定义 | 保留原因 |
|---|---|---|
| 模型协议与 Forge transport | `ProtocolVersion.java` 的 `CURRENT` / `TRANSPORT_VERSION` | 独立的网络会话契约 |
| 表达式 target wire Schema | `ExpressionProtocol.java` 的 `SCHEMA_VERSION` | 网络层的目标身份描述，不随本地编译缓存迭代 |
| Portable Program 编码 | `PortableProgramCodecs.v1()` | 对外 program wire 编码，不等同于私有编译制品版本 |
| Artifact envelope 家族标记 | `ArtifactCodecs.v1()` | 识别封装格式家族，内部组件兼容由引擎制品 ABI 约束 |
| Java 源码 / 目标 / 字节码版本 | `JavaCompilerOptions.java17()` | 编译目标环境 |
| Semaweave 制品 ABI | `ArtifactAbi.VERSION` / `EngineAbi.current()` | 覆盖引擎语义、runtime、codegen、backend 与 normalizer 以及内部 AOT 制品格式；独立于宿主动画 ABI，宿主不另加独立的引擎版本门槛 |
| Janino 实现版本 | `JaninoJavaCompilerBackend.IMPLEMENTATION_VERSION` 与 backend descriptor 的源码指纹 | 标识实际编译器实现与内容身份 |
| 身份 hash 算法 | `ExpressionIdentityHash.java` 的 `descriptor()` | 算法标识，不是缓存维护计数器 |
| 子上下文默认适配器 | `ContextTypes.create()` 的默认 adapter descriptor | 未注册 adapter 时的占位描述 |
| 扩展 checker manifest | `ManifestWriter.java` 的 `VERSION` | 外部扩展兼容性检查元数据 |

Registry 声明、事件目录、共享表达式语义、实际类与成员签名，以及 OS、CPU 架构与 SIMD 能力的内容指纹均继续保留。raw 模型转换 profile、内置模型索引和历史导入格式各自按用途独立维护，不能替代运行期 ABI。
