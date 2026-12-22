# platform-baselines

- Requirement: [REQ.platform-availability](../requirements/req-platform-availability.md#reqplatform-availability)
- Select: OS 与 ISA 基线、双目录政策、native 自包含分发、社区与 Android 启动器
- Needs:
  - 普通运行内容失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.bounded-platform-support

- Claim: 主线仅适配主流平台及明确的最低系统与 CPU 基线组合，其余交由社区 fork 维护。
- Rationale: native 库统一随 jar 分发，扩大矩阵会推高体积与维护成本，迁就停服平台也会限制新能力利用。

### BC.minimum-platform-baselines

- Claim: 主线以下表为最低可用性基线，且环境须能运行所需 JDK、Minecraft Java 与 Forge。

| 平台 | 最低系统基线 | 最低 CPU 基线 |
|---|---|---|
| Windows | Windows 7 SP1 | x86-64-v1 |
| Linux | Ubuntu 14.04；Linux 3.13.9 / glibc 2.19 | x86-64-v1 |
| Android | Android 9.0 / API 28 | ARMv8-A |
| macOS | macOS 14.5 | Apple M1 |

以上为适配目标，实际验证进度见下游状态文档；达标不保证任意启动器、驱动或模组组合均可用。

### BC.global-model-directory-selection

- Claim: 设立用户级（全局）与实例级两套独立模型数据与缓存目录，启动时固定且运行中不切换；全局目录不可用时整组降级至实例目录，不构成启动失败。两套目录隔离维护，且不扩大平台 native 适配承诺。

### BC.native-distribution-is-self-contained

- Claim: 各平台 native 制品随 jar 自包含分发，宿主依赖仅限内核接口、libc 及伴生系统库（如 libm、libdl）；C++ runtime（含 macOS libc++）及其他库均自包含，不要求玩家额外安装运行库。

### BC.community-platform-support-boundary

- Claim: 非主流平台、已停服早期系统（Windows XP/Vista、CentOS 7 等）及受动态库签名限制的 iOS 交由社区 fork 维护。规划中的 native provider 扩展 API（Horizon: future）不视为已实现或主线承诺。

## DD.android-via-community-launchers

- Claim: 仅在满足前置条件的 Android 社区启动器中运行，不将任意移动启动器列入适配，也不自行承担游戏与 JVM 的移动移植。
- Rationale: 复用社区成熟启动器即可提供移动端基础可用性。

### BC.android-launcher-runtime-prerequisite

- Claim: Android 启动器须配置 `MOD_ANDROID_RUNTIME`，指向存放 YSM native 且与 `libjvm.so` 同属同一 native library namespace 的目录；未满足者不在适配承诺内（主线仍为 Minecraft 1.20.1 Forge）。
