# platform-baselines

- Requirement: [REQ.platform-availability](../requirements/req-platform-availability.md#reqplatform-availability)
- Select: OS 与 ISA 基线、双目录政策、native 自包含分发、社区与 Android 启动器
- Needs:
  - 普通运行内容失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.bounded-platform-support

- Claim: 主线适配运行 Minecraft Java 版的主流平台，采用明确的最低平台组合；其余平台的适配交由社区 fork 维护。
- Rationale: 各平台所需的 native 库统一随模组 jar 分发，扩大支持矩阵会同时推高 jar 体积、验证组合与持续维护成本，且适配已停止支持的早期平台会限制较新平台能力的利用。

### BC.minimum-platform-baselines

- Claim: 主线以下表组合作为最低可用性基线，同时运行环境必须能运行本主线要求的 JDK、Minecraft Java 与 Forge。

| 平台 | 最低系统基线 | 最低 CPU 基线 |
|---|---|---|
| Windows | Windows 7 SP1 | x86-64-v1 |
| Linux | Ubuntu 14.04；Linux 3.13.9 / glibc 2.19 | x86-64-v1 |
| Android | Android 9.0 / API 28 | ARMv8-A |
| macOS | macOS 14.5 | Apple M1 |

上述基线属于适配目标，实际支持与验证进度由下游状态文档维护；达到系统与 CPU 基线并不等于任意启动器、驱动或模组组合均可用。

### BC.global-model-directory-selection

- Claim: YSM 设立用户级（全局）与游戏实例级两套模型数据与缓存目录。全局目录在启动时整组判定并固定至进程结束，运行中不再重新选根；全局目录或其共享存储能力不可用时，整组降级至实例目录，这类普通配置失败不升级为模组启动失败。

全局目录必须位于当前游戏工作目录之外，不得通过符号链接绕过隔离边界。本地与全局目录的缓存清理资格与结果各自独立判断，不因另一侧被占用或未到期而一并跳过。具体路径映射与探测规则由下游架构文档定义，且目录政策不扩展为完整的 macOS native 移植承诺。

### BC.native-distribution-is-self-contained

- Claim: 所有平台的 YSM native 制品随模组 jar 自包含分发。对宿主环境的外部运行库依赖仅限于内核接口、libc 及伴生系统库（如 libm、libdl）；C++ runtime（含 macOS 的 libc++）及其他所需库均由随 jar 分发的制品自包含提供，不要求玩家安装额外运行库。

### BC.community-platform-support-boundary

- Claim: 非主流平台以及 Windows XP、Vista、CentOS 7 等已停止支持且使用量极低的目标均不在主线适配范围，交由社区 fork 维护。iOS 虽有社区启动器，但其动态库签名机制阻碍 native 适配，亦不列入主线支持范围。

后续规划提供 native provider 扩展 API 以承接社区平台适配（Horizon: future），该能力尚未实现，也不意味着将社区平台纳入主线维护与可用性承诺。

## DD.android-via-community-launchers

- Claim: YSM 仅在满足前置条件的 Android 社区启动器环境中运行，不把任意移动启动器都列入适配目标，也不自行承担完整游戏与 Java 运行环境的移动移植工作。
- Rationale: 社区已形成开箱即用且稳定性合格的 Android 启动器，复用这些环境即可提供移动端基础可用性。

### BC.android-launcher-runtime-prerequisite

- Claim: Android 启动器必须配置 `MOD_ANDROID_RUNTIME`，指向用于存放 YSM native 文件且与 `libjvm.so` 同属同一 native library namespace 的目录，确保模组库能被 JVM 正常加载；未满足该前提的启动器不在适配承诺内（主线范围仍为 Minecraft 1.20.1 Forge）。
