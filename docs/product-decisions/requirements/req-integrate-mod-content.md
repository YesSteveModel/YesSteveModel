# REQ.integrate-mod-content

- Claim: 通过联动补回因系统替换失效的外部模组关联表现，组合外部装备、动作、状态查询与高级材质能力，同时保持各方玩法职责独立。
- Decision-status: Complete
- Motivation: [PG.compose-mod-presentation](../shared.md#pgcompose-mod-presentation); [SCN.replacement-breaks-dependent-content](../shared.md#scnreplacement-breaks-dependent-content)
- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation); [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Needs:
  - 玩法边界: [DD.rendering-only-replacement](req-render-model-consistently.md#ddrendering-only-replacement)
  - 侵入与降级: [DD.intrusive-change-needs-adjudication](../decisions/integration-risk.md#ddintrusive-change-needs-adjudication); [DD.local-failure-degradation](../decisions/failure-isolation.md#ddlocal-failure-degradation)
  - 附着、动作与状态: [DD.preserve-vanilla-attachments](req-render-model-consistently.md#ddpreserve-vanilla-attachments); [DD.model-controller-overrides-builtins](../decisions/bone-and-controller.md#ddmodel-controller-overrides-builtins); [DD.client-evaluates-visible-state](../decisions/animation-sampling.md#ddclient-evaluates-visible-state)

## DD.compose-external-models-and-animation

- Claim: 外部武器、装备模型与特效接入 YSM 角色呈现，由 YSM 补齐角色动作适配；联动不得改变外部模组的伤害、判定、装备能力或玩法状态。
- Rationale: 复用成熟外部资产并补回角色动作，避免重制资产与越权修改玩法。

| 联动内容 | 外部职责 | YSM 职责 |
|---|---|---|
| TaCZ | 枪械模型、特效与玩法 | 接入枪械渲染，提供持枪/开枪/匍匐动画 |
| SlashBlade | 太刀模型、特效与玩法 | 提供连招动画 |
| Sophisticated Backpacks | 背包模型与玩法 | 接入背包渲染 |

## DD.expose-integration-state-to-creators

- Claim: 脚本可只读查询外部联动中与表现相关的状态（如 Curios 佩戴饰品类型），仅用于外观与动作表现，不取代外部玩法判定。
- Rationale: 开放状态查询让创作者自行适配多样作品，避免硬编码。

## DD.use-provider-render-capabilities

- Claim: 复用宿主渲染提供方的 PBR 能力（Forge 主线对接 Oculus；Fabric 对应 Iris 仅作跨端对照，不扩大当前平台范围），不另建全局渲染管线，也不承诺兼容任意提供方版本。
- Rationale: 复用既有管线避免冲突；缺失或不兼容时按可选联动降级。

## DD.open-integration-to-external-adapters

- Horizon: future
- Claim: 规划提供公共适配能力，支持外部模组直接适配或第三方桥接组合；外部适配须遵守视觉边界、不授予玩法或模型资源所有权并服从失败隔离。当前仅开放脚本函数扩展子范围，模型与渲染完整适配仍属 future。
- Rationale: 系统替换波及组合超出 YSM 单独维护上限，开放外部适配可分担长期成本。

## Uses

- [BC.incompatible-integration-is-optional](../decisions/integration-risk.md#bcincompatible-integration-is-optional)
