# REQ.platform-availability

- Claim: YSM 在明确的系统与 CPU 基线上提供基础可用性，控制分发体积和平台维护成本，并保留高端设备的内容呈现与性能空间。
- Decision-status: Complete
- Motivation: [PG.maintainable-open-mainline](../shared.md#pgmaintainable-open-mainline)

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| OS 与 ISA 基线、双目录政策、native 自包含分发、社区与 Android 启动器 | 主线仅适配主流 OS 与最低 CPU 基线组合，其余交由社区 fork；设立用户级与实例级双目录；native 随 jar 自包含；Android 仅适配满足前置条件的社区启动器 | [platform-baselines](../decisions/platform-baselines.md) |
| 受限设备基础可用性、高端效果、帧率边界、设备默认配置 | 优化优先发挥高端设备的性能与视觉能力，同时为最低基线设备保留基础可用性，按设备提供保守默认配置且不作硬帧率承诺 | [device-quality](../decisions/device-quality.md) |
