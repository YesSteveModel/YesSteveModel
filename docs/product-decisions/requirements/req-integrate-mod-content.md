# REQ.integrate-mod-content

- Claim: 通过联动补回系统替换导致的外部模组表现损失，组合装备、动作、状态查询与高级材质能力，并保持各方玩法独立。
- Decision-status: Complete
- Motivation: [PG.compose-mod-presentation](../shared.md#pgcompose-mod-presentation); [SCN.replacement-breaks-dependent-content](../shared.md#scnreplacement-breaks-dependent-content)
- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation); [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Needs:
  - 边界与基线: [侵入裁决](../decisions/integration-risk.md#ddintrusive-change-needs-adjudication); [原版附着](req-render-model-consistently.md#ddpreserve-vanilla-attachments); [动作基线](../decisions/bone-and-controller.md#ddmodel-controller-overrides-builtins)

## DD.compose-external-models-and-animation

- Claim: 外部武器与装备模型及特效接入 YSM 呈现并补齐角色动作；不改变外部伤害、判定、装备能力或玩法状态。
- Rationale: 复用外部资产并补回角色动作，避免重制。

| 联动内容 | 外部职责 | YSM 职责 |
|---|---|---|
| TaCZ | 枪械模型、特效与玩法 | 接入枪械渲染，提供持枪/开枪/匍匐动画 |
| SlashBlade | 太刀模型、特效与玩法 | 提供连招动画 |
| Sophisticated Backpacks | 背包模型与玩法 | 接入背包渲染 |

## DD.expose-integration-state-to-creators

- Claim: 脚本只读查询联动表现状态（如 Curios 饰品类型），仅用于外观与动作，不取代外部玩法裁决。
- Rationale: 避免为各类作品硬编码。

## DD.use-provider-render-capabilities

- Claim: 复用宿主渲染提供方 PBR 能力（Forge 对接 Oculus，Fabric 对应 Iris 仅作对照，不扩大平台范围），不另建管线，不承诺兼容任意版本。
- Rationale: 复用既有管线避免冲突。

## DD.open-integration-to-external-adapters

- Horizon: future
- Claim: 未来提供公共 API，支持外部模组直接适配或第三方桥接；须遵守视觉与失败隔离边界，不授予玩法或资源所有权。
- Rationale: 分担替换带来的长期适配成本。

## Uses

- [可选联动降级](../decisions/integration-risk.md#bcincompatible-integration-is-optional)
