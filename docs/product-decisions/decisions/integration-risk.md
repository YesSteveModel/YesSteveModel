# integration-risk

- Requirement: [REQ.preserve-gameplay-and-availability](../requirements/req-preserve-gameplay-and-availability.md#reqpreserve-gameplay-and-availability)
- Select: 可选联动降级、侵入范围与人工例外
- Needs:
  - 处理可选联动失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 判断既有替换授权: [CON.visual-only-scope](../shared.md#convisual-only-scope)

### BC.incompatible-integration-is-optional

- Decision: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
- Claim: 可选联动缺失或版本不匹配不得阻断游戏启动；若无法降级或降级成本过高，该组合只能提交人工裁决，不得自动获得启动失败例外。

## DD.intrusive-change-needs-adjudication

- Constraints: [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Claim: 只有经人工明确并写入产品目标的内容才允许被显式修改或取代；任何无法安全降级的高风险宿主管线侵入，必须具备经人工决策确认的产品依据，尚未定案不等于已接受。
- Rationale: 渲染与流程替换可能截断宿主管线并波及无关模组，实现便利不足以抵偿外部故障与维护代价。

### BC.intrusion-exception-is-specific

- Claim: 每项无法满足默认降级原则的侵入例外必须具体记录触发条件、侵入点、受影响对象、完整风险传播、既有防护、降级不可行理由、真实需求、证据与人工接受范围。
