# device-quality

- Requirement: [REQ.platform-availability](../requirements/req-platform-availability.md#reqplatform-availability)
- Select: 受限设备基础可用性、高端效果、帧率边界、设备默认配置
- Needs:
  - 判定最低适配范围: [BC.minimum-platform-baselines](platform-baselines.md#bcminimum-platform-baselines)
  - 评估工作量与性能目标: [DD.main-loop-has-priority](workload-budget.md#ddmain-loop-has-priority)

## DD.high-end-quality-with-basic-availability

- Claim: 在选定平台范围内，优化优先发挥高端设备的性能与视觉能力，同时为达到最低基线的老旧和移动等受限设备保留基础可用性。
- Rationale: 高端设备承载优质视觉效果的主要优化价值，受限设备则需要能参与基本模型玩法；两者不必承担相同效果与处理成本，基础可用性与高端优化都应保留各自价值。

### BC.basic-availability-preserves-high-end-capabilities

- Claim: 最低基线仅保障基础可用性，不承诺所有模组内容与高级效果均可用或性能达标；不得为统一到最低基线而削减高端设备的内容呈现能力或性能，也不得阻止高端设备利用较新的平台能力。基础体验观测参考为 Intel 第八代桌面 i5、核显与 4 GB 内存，仅用于横向比较优化效果，不作为硬门槛。

### BC.frame-rate-depends-on-content

- Claim: 实际客户端帧率受模型规模、同屏玩家数量与运行环境影响，YSM 不作严格帧率承诺；性能目标用于优化，不构成任意内容和规模下的帧率保证。

### BC.device-derived-configuration-defaults

- Claim: YSM 根据设备硬件与内存条件给出统一分档，仅用于决定缺失配置的保守默认值，绝不覆盖玩家的合法显式配置。关键信息未知、探测失败或受限设备一律采用低配默认；分档本身不构成帧率保证。具体分档判据与配置项映射由下游架构文档维护。
