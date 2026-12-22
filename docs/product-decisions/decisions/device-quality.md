# device-quality

- Requirement: [REQ.platform-availability](../requirements/req-platform-availability.md#reqplatform-availability)
- Select: 受限设备基础可用性、高端效果、帧率边界、设备默认配置
- Needs:
  - 判定最低适配范围: [BC.minimum-platform-baselines](platform-baselines.md#bcminimum-platform-baselines)
  - 评估工作量与性能目标: [DD.main-loop-has-priority](workload-budget.md#ddmain-loop-has-priority)

## DD.high-end-quality-with-basic-availability

- Claim: 优先发挥高端设备的性能与视觉能力，同时为最低基线设备保留基础可用性。
- Rationale: 高端设备承载视觉优化主要价值，受限设备重在参与基本玩法，两者不必承担相同效果与成本。

### BC.basic-availability-preserves-high-end-capabilities

- Claim: 最低基线仅保基础可用性，不承诺全部高级效果可用或达标；不得为迁就最低基线削减高端呈现或新平台能力利用。基础参考（Intel 八代 i5、核显、4 GB 内存）仅作横向对比，非硬门槛。

### BC.frame-rate-depends-on-content

- Claim: 帧率取决于模型规模、同屏人数与运行环境，不作严格帧率承诺；性能目标仅用于优化引导。

### BC.device-derived-configuration-defaults

- Claim: 按硬件与内存条件为缺失配置提供保守默认分档，绝不覆盖显式配置；探测失败或受限设备采用低配默认，分档不构成帧率保证。
