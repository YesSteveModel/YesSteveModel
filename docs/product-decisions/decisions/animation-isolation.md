# animation-isolation

- Requirement: [REQ.evaluate-entity-animation](../requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)
- Select: 实体状态隔离、多 pass 副作用去重与单动画失败
- Needs:
  - 跨客户端协调状态: [DD.script-selects-sync-values](script-sync.md#ddscript-selects-sync-values)
  - 模型绑定与资源生存期: [DD.single-current-catalog](catalog-publication.md#ddsingle-current-catalog)
  - 单动画失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)

## DD.animation-state-is-entity-local

- Claim: 动画求值中的可变状态（控制器进度、脚本内存、随机结果、骨骼姿态等）按实体严格隔离；跨客户端需要协调的数据只能通过明确同步语义传播。
- Rationale: 多个实体复用同一模型资产不意味着共享动作状态，否则一个实体的动作会污染另一实体的表现。

## DD.render-observation-does-not-repeat-actions

- Claim: 对同一次逻辑推进结果增加界面、世界或额外渲染 pass 观察，不得重新执行已发生的脚本动作、粒子、同步事件或声音；此约束不承诺主时间线的动作次数与帧率无关。普通副作用动作在触发当下即生效，后续求值失败不承诺撤销已发出的动作。
- Rationale: 重复观察同一帧结果并非新的播放生命周期，不能由此重复消耗副作用；同时副作用不引入事务回滚成本。

### BC.animation-failure-is-local

- Decision: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
- Claim: 单个动画的确定性读取、解析或绑定失败只影响该动画，不使其他已验证动画失效；仅当错误阻断整体模型逻辑时才进入严重模型错误降级。
