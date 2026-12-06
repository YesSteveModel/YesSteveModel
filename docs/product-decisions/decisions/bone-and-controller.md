# bone-and-controller

- Requirement: [REQ.evaluate-entity-animation](../requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)
- Select: 层级姿态与可覆盖复用的动作基线
- Needs:
  - 默认动画可用性: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)
  - 区分默认动画 best-effort 与明确支持的求值语义: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)

## DD.hierarchical-bone-animation

- Claim: 动画通过骨骼的旋转、缩放和位移驱动层级组织的体素几何体；子骨骼的可见位置与朝向继承父骨骼姿态，但该继承承诺不自动扩展为颜色、发光等其他属性。
- Rationale: 沿用基岩版骨骼层级创作体系，使父子部件协同运动，同时避免将姿态变换与材质/光照属性耦合。

## DD.model-controller-overrides-builtins

- Claim: YSM 为走路、跑步、游泳、攻击、受击等原版动作提供内置控制与可复用默认动画基线；模型可显式覆盖特定控制逻辑，未覆盖部分沿用内置逻辑并遵守同一动画语义。所有动作仅作用于表现，不改变碰撞、伤害、攻击距离或移动能力。
- Rationale: 系统替换后须补回基础动作反馈并降低每个作品从零制作的成本，同时保留创作者对动作控制权的覆盖能力。

### BC.missing-animation-is-not-model-failure

- Claim: 普通模型缺少走路、跑步等标准动画时，继续使用该模型并借用默认模型的对应动画；这属于正常的输入补全，不触发整模型回退，也不归类为严重模型错误。

### BC.animation-reuse-does-not-guarantee-artistic-fit

- Claim: 默认动画保持通用性并尽力维护向后兼容，但具体视觉适配属于 best-effort；YSM 不为任意体型或骨骼结构的模型保证默认动画的艺术适配，也不代创作者强制定义最小骨骼或必要动作集合。此边界不豁免动画复用机制与已支持求值语义的正确性。
