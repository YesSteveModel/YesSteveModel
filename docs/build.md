# 构建指南

当前 Java 工程依赖单独构建的 native 库，因此在本地运行和打包前，都需要先手动准备好配套的 native 库。

## 构建脚本

根 `build.gradle` 配置生产依赖、Forge 开发运行、制品打包、默认单测、独立 Mock 测试（`serverMockTest`）和跨进程存储测试（`storageProcessTest`）。其余专项配置拆分在以下脚本中：

- [`declaration.gradle`](../gradle/declaration.gradle)：注解处理器自举、ASM 隔离和处理器测试。
- [`benchmark.gradle`](../gradle/benchmark.gradle)：JMH 微基准、百人无头压测（`serverScaleLoad`）与受控读句柄观测。
- [`expression-verification.gradle`](../gradle/expression-verification.gradle)：依赖收据、打包验证以及跨 JVM 的冷热加载验证。
- [`sound-verification.gradle`](../gradle/sound-verification.gradle)：成品声音接口与方法引用的链接验证。

[`schema.gradle`](../gradle/schema.gradle) 会在各脚本配置完源码目录后应用，负责 Protobuf 生成源码及其任务依赖。

## 开发环境运行

1. 按照 native 仓库中的 `docs/build.md` 构建当前平台的 native 库。
2. 在 Java 项目根目录编辑 `local.properties`，将 `ysm.native_path` 设置为生成的 native 库的绝对路径。
    - 如果该文件尚不存在，可以先执行一次下一步的 `runClient`；Gradle 会在首次运行时自动生成它，修改后再重新运行。
    - `local.properties` 仅用于保存本机开发配置，已被 Git 忽略，不会进入版本控制。
    - 在 Windows 上建议使用 `/` 作为路径分隔符，避免 `.properties` 文件将反斜杠解释为转义字符。
    - 如需设置跟踪初值，在 `local.properties` 中设置对应的 `ysm.trace_<category>=true`。例如 `ysm.trace_network=true` 会给所有 Forge 开发启动任务注入 `YSM_TRACE_NETWORK=1`。直接启动进程时，`YSM_TRACE_<CATEGORY>` 存在即开启，包括空值和 `0`。
3. 在 Java 项目根目录启动客户端：

   ```bash
   ./gradlew runClient
   ```

   Windows PowerShell 使用：

   ```powershell
   .\gradlew.bat runClient
   ```

## 运行时跟踪

`/ysmclient trace` 列出本客户端的 `network`、`storage`、`resource`、`entity`、`animation` 和 `gui` 开关。`/ysm trace` 列出当前逻辑服务端的前四类，查询和修改均要求命令源具有 level 2 权限。附加类别查询单项，再附加 `true` 或 `false` 设置。客户端覆盖随客户端保留，每个新服务端从环境重新取初值。单人游戏可独立控制两端。

`storage` 按请求所属的逻辑端记录。哈希和传输的文件通道、Catalog 清单的输入流分别记录打开与关闭。清单能打开但解析失败时，仍计入实际打开和关闭。读取本地封面时只计一次读取的成败，后续校验或解码有各自的结果。驻留封面复用无需读取文件。

`entity` 跟踪真实收藏、模型选择、安装和 default 回退。客户端 `animation` 跟踪 gameplay、effects、纹理、轮盘和 roaming 的接纳及应用，以及实际的播放、控制器转换和 `ysm.sync` 执行。查询 `animation` 时可见全局、面板目标或关闭的有效范围。`gui` 只控制预览主体的实体和动画跟踪，仍需开启相应类别。真实收藏与选择、预览引发的网络、存储和资源工作各按所属类别报告。

`/ysmclient overlay true|false` 设置游戏内日志窗，省略值可查询手动设置和当前显隐。Alt+B 或 `/ysmclient debug [目标]` 成功进入动画调试时临时显示日志窗，并跟踪所选目标的 ANIMATION。面板内设置 `animation false` 会静音本次调试的动画跟踪，换目标继续静音，退出后重进可恢复目标跟踪。

日志窗按自身显隐尽力显示本端报告，报告仍调用对应的宿主日志方法。日志窗可见时，Alt+P 打开布局编辑，窗口内拖动可移动，右下角手柄可调整宽高，滚轮调整字号。Esc 或再次按 Alt+P 结束编辑。日志窗隐藏时，Alt+P 打开额外玩家渲染配置。

## 网络诊断

两端可分别通过 `network` 打开本端的 `[NETWORK]` INFO。客户端逐包记录收发阶段，并汇总分片进度。服务端按方向和消息种类汇总，资产传输、分片、属性同步和选择同步按 `peer` 标记对端玩家。带 `transfer` 的进度可定位到单次传输。按玩家和传输分别核对同一批计数。计数字段用 `c2s` 或 `s2c` 标方向，按对端玩家记录的服务端出站资产和状态同步用 `s2c_u` 标单发。状态广播使用 `s2c_b`，按每位目标玩家累计。以 `ServerFlags` 为例，首次激活时发送给该玩家，之后设置变化时广播给已激活的玩家。标记后接[协议消息 ID](standards/protocol-v1/README.md#消息注册)和阶段。无法识别的消息使用 `unk`。

| 字段后缀 | 计量点 |
| --- | --- |
| `try`、`sub`、`fail` | 普通发送的帧尝试、宿主传输接手和提交失败。 |
| `enq`、`erej` | 资源分发或状态同步的入队和入队拒绝。 |
| `dtry`、`dsub`、`dfail` | 资源和状态分发调用 `TransportPort` 的尝试、接手和失败次数。输送同一分片的每次重试各计一次尝试。 |
| `dbytes`、`upload_bytes` | 服务端分发和客户端预览上传各自成功提交的 YSM 帧字节，包含 YSM 帧头，计量止于宿主封包之前。 |
| `fragment_accept`、`fragment_bytes` | 客户端实际接纳的分片数及载荷字节，按传输 ID 汇总。 |
| `rx`、`ok`、`drop` | 接收端实收、通过帧与 Protobuf 校验、协议入口或后续处理方明确拒绝。成功解码后又被拒绝的消息同时计入 `ok` 和 `drop`。`drop` 也包含发送端因通道缺失而丢弃的消息。 |

目录分片拒绝的样例区分 `invalid-catalog-wire`（组装拒绝）和 `missing-collection`（接收方已无目录组装对象）。预览通知的模型标识或容器 ID 无效时，样例为 `invalid-preview-notice`。

资产传输记录建立、进入分发队列、完成组装、取消、失败和分发关闭回调。服务端分发另记录单用户硬限拒绝、软限调度、连接不可写、写队列高水位以及全局带宽等待。软限和等待分别计进入、持续、恢复和结束。服务端摘要的样例记录传输 ID 和原因。客户端单独报告传输的建立和结果。连续跟踪时按窗口结算，停服和切换开关时可能丢失待报告的诊断。

排查时用发送端的接手量对照接收端的实收量，再查看实体或动画跟踪中的业务结果。关闭 `network` 后跳过高频诊断格式化，业务告警和错误按各自条件写入。

## 构建 JAR

1. 按照同一份 native 构建指南，分别构建需要支持的各平台 native 库。
2. 将四个目标平台的配套库放入 `src/main/resources/META-INF/native/`：Windows x86_64 对应 `ysm.dll`，GNU/Linux x86_64 对应 `libysm.so`，Android arm64 对应 `libysm-android.so`，macOS arm64 对应 `libysm.dylib`。其中 Android 构建生成的 `libysm.so` 需要改名为 `libysm-android.so`。该资源目录不进入版本控制。
3. 在 Java 项目根目录从干净输出构建主包及配套附件。

   ```bash
   ./gradlew clean releaseWithDocumentation
   ```

   Windows PowerShell 使用以下命令。

   ```powershell
   .\gradlew.bat clean releaseWithDocumentation
   ```

命令成功后，从 `build/libs/` 取同批文件。文件名中的 `<mod_version>` 取自 `gradle.properties`。

| 用途 | 文件名 |
| --- | --- |
| 发布主包 | `ysm-<mod_version>.jar` |
| 配套源码 | `ysm-<mod_version>-sources.jar` |
| 配套 Javadoc | `ysm-<mod_version>-javadoc.jar` |

发布以本次 `releaseWithDocumentation` 成功为准。失败后修复报告中的输入或制品，再重新构建。只需运行包时可执行 `shadowJar`。附属工程的用法见[扩展模组接入](extension-compatibility.md#接入)。

运行 `.\gradlew.bat verifyPackagedNativeStorage` 可以检查这四个 native 资源是否齐全，并用当前平台的包内库执行真实的存储读写与协调验证。该探针只加载最终 JAR 中的生产类、直接提取包内库，不读取 `YSM_NATIVE_PATH` 或 `local.properties`。`check` 任务已包含此检查；其余三个平台的运行时行为和最低系统版本仍需在对应环境下验证。

五类存储业务桥要求 Java 侧与四个平台的 native 库来自同一套配套构建——即使 Native ABI 标记相同，也不能保证旧库包含当前新增的 JNI 入口。目前 Windows 包内探针覆盖 allocator、Catalog、Remote、Bake、PlayerData 及根协调桥；其余三个平台库仅有交叉编译、资源 hash 与导出和依赖检查的证据。

运行 `.\gradlew.bat verifyPackagedSoundLinkage` 可以验证成品声音接口的普通调用与方法引用。该任务从最终 JAR 加载声音管理器及其实现，并借助开发环境提供的 Minecraft 类定义完成链接校验，不启动游戏也不会调用 Minecraft 方法。`check` 任务同样包含此检查；实际音频设备与游戏内播放行为仍需单独验证。

`shadowJar` 关闭了依赖项 `Multi-Release` 属性的自动传播。目前依赖中的版本化条目只包含已被 Shadow 剔除的模块描述符，如果保留 `Multi-Release` 属性，Forge 在扫描不存在的 `META-INF/versions/` 时会崩溃。`verifyExpressionRuntimeBundle` 会校验该属性与版本化条目是否一致；以后如果新增包含真实版本化实现的依赖，需要重新评估这项配置。

## 表达式引擎依赖

Semaweave 引擎和定制 Janino 来自仓库 `libs/` 中的两份配套 JAR。引擎内含 Janino 后端。打包验证读取引擎源码收据，并记录两份 JAR 的 SHA-256。

源码、Javadoc 和 test fixtures 不会打进运行包。`ysmImplementation` 显式声明了 POM 中的运行依赖 `commons-compiler:3.1.12`。引擎生产依赖的 `fastutil:8.5.9` 直接复用游戏提供的同版本类，不另行打包或 relocate；运行时的 `asm` 与 `asm-tree` 同样复用 Forge 提供的版本，工程仅在编译和测试阶段声明 `9.7.1`，不会打包或 relocate 运行时 ASM。Mixin 插件使用 Forge 的 ASM 以匹配 `IMixinConfigPlugin` 回调。注解处理器则继续内嵌私有 ASM，因为扩展项目的 processor classpath 不保证提供 ASM。

`shadowJar` 会将 Semaweave、Janino 和 `commons-compiler` 重定位到 `com.elfmcys.ysm.internal.expression` 包下。Semaweave 会根据实际加载的引擎包名生成代码，无需额外改写字符串，宿主只需从 manifest 的 `rootBinaryName()` 或 `generatedPackage()` 读取生成名称。更新依赖后，运行 `.\gradlew.bat verifyExpressionRuntimeBundle`，即可检查依赖指纹、源码收据、包名隔离、Mixin 插件 ABI，以及从最终 JAR 编译、加载和执行表达式的结果。

## QuickBuffers 源码配对

更新 `libs/` 中的定制 QuickBuffers runtime 时，在同一干净 fork revision 生产二进制，并用 `git -c core.autocrlf=false archive --format=zip` 导出该 revision 下的 `quickbuf-runtime/src/main/java` Git tree，令 Java 包路径直接位于归档根目录。以生产输出核对二进制，再登记 fork revision、`git rev-parse <revision>:quickbuf-runtime/src/main/java` 得到的 tree 和两个 JAR 的实际 SHA-256。二进制、源码归档与配对记录一同提交。

配套源码构建会按记录验证实际输入的两个摘要。版权与许可见仓库根目录的 `NOTICE.md`。

## Java 代码格式

数据库相关测试通过 `YSM_NATIVE_PATH` 加载生产 native 库。`NativeStorageIntegrationTest` 随 `test` 运行。`SharedStorageProcessTest` 通过 `storageProcessTest` 启动独立 JVM，也由 `check` 执行。`DatabaseWorkTest` 验证有界执行与关闭逻辑。`CachePrunerTest` 与 `CacheMaintenanceTest` 覆盖两级缓存池策略、来源覆盖、逐根目录清理周期以及命令交错。`SharedStorageProcessTest` 还覆盖两池连续时间窗口、崩溃恢复以及深目录路径下的冷热读取。测试依赖的 `sqlite-jdbc` 用于建立外部数据库观察并验证同 JVM 共存。生产包只使用私有 native SQLite。

`PlayerPreferencesTest` 验证按 UUID 存储的偏好、首次继承以及非法记录保留；`StorageWriteBufferTest` 验证刷盘周期、逐项反馈以及清除与关闭的竞态。`SharedStorageProcessTest` 的 SQLite 场景还覆盖独立 JVM 下的偏好读写和 usage max 统计。

代码格式检查使用 Spotless：在项目根目录运行 `./gradlew spotlessApply` 自动格式化，运行 `./gradlew spotlessCheck` 检查格式（Windows PowerShell 使用 `.\gradlew.bat`），`check` 任务已包含格式检查。

Spotless 覆盖手写 Java 源码、测试、验证程序和 `buildSrc` 下的 Java 源码，排除生成源码与资源目录。格式器固定为 Eclipse JDT 4.26，规则文件为 `config/spotless/eclipse-codestyle.xml`，配置来源和许可见 `config/spotless/README.md`。

## ABI 与表达式依赖

五个全局 ABI 统一在 `AbiVersion` 中维护，native 侧在 `abi_version.h` 中维护相同值的 native ABI。各版本的覆盖范围见[当前 ABI 版本](abi/current.md)，版本迭代与兼容门禁见[维护规则](abi/maintenance.md)。

Semaweave 的制品 ABI 由 `ArtifactAbi.VERSION` 独立定义。YSM 编译时不会把引擎 ABI 与 `AbiVersion.CACHE_ANIMATION` 做绑定比较，宿主只保留实际引擎包名和编译身份，不额外拼接或校验引擎 ABI；引擎自身的期望版本、格式与加载器校验仍照常执行。更新依赖后，按上一节步骤运行打包验证即可。
