# bone-and-controller

- Requirement: [REQ.evaluate-entity-animation](../requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)
- Select: 层级姿态与可覆盖复用的动作基线
- Needs:
  - 默认动画可用性: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)
  - 区分默认动画与明确支持语义: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)

## DD.hierarchical-bone-animation

- Claim: 动画通过骨骼旋转、缩放与位移驱动层级组织的体素几何体；子骨骼仅继承父骨骼姿态，不自动继承颜色、发光等其他属性。
- Rationale: 沿用基岩版骨骼层级创作体系，同时避免将姿态变换与材质/光照属性耦合。

## DD.model-controller-overrides-builtins

- Claim: YSM 为走路、跑步、游泳、攻击、受击等原版动作提供内置控制与可复用默认动画基线；模型可显式覆盖特定控制逻辑，未覆盖部分沿用内置逻辑并遵守同一语义，缺少标准动画时借用默认模型对应动画（属正常补全而非模型故障）。
- Rationale: 系统替换后须补回基础动作反馈并降低创作成本，同时保留创作者对动作控制权的覆盖能力。

### BC.animation-reuse-does-not-guarantee-artistic-fit

- Claim: 默认动画保持通用并尽力维护向后兼容，但不对任意体型或骨骼结构保证艺术适配，也不强制定义最小骨骼或动作集；此边界不豁免复用机制与受支持求值语义的正确性。
