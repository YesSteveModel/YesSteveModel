# player-state-sync

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: 观察者状态取得、best-effort、游戏事实与本地输入
- Needs:
  - 观察者主动限制本机表现: [DD.local-player-controls-presentation](../requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 输入校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)
  - 游戏事实保护: [CON.visual-only-scope](../shared.md#convisual-only-scope)

## DD.presentation-sync-is-best-effort

- Claim: 服务端与客户端之间及不同客户端之间的模型表现同步按观察范围分发，统一采用 best-effort。
- Rationale: 不同观察者的采样时刻与网络延迟天然不同，且模组同步只服务于视觉表现、不参与玩法判定；要求强一致或历史补发会引入等待与带宽开销，复用游戏实体追踪并采用初始快照加增量即可平衡体验与成本。

### BC.tracking-snapshot-and-delta-sync

- Claim: 服务端接纳并保存合法状态不依赖当前是否存在观察者。新加入的观察者先取得当前同步范围内的表现快照（不复制实体全部字段，也不补发历史事件），随后仅向当前有效观察者按 best-effort 分发增量与瞬时事件。

### BC.sync-drift-is-not-fatal

- Claim: 模型选择与动画状态尽力保持接近，允许乱序、延迟、遗漏与短时漂移，同步或发送失败不得阻塞渲染、tick 或回滚本地选择与服务端权威事实。前次选择的迟到状态不得混入当前选择；客户端消费服务端发给本人的[权威裁决与强制默认](model-authorization.md#bcselection-and-wheel-are-authorized)，避免将自身常规回显误作外部变更。

## DD.game-state-plus-mod-projection

- Claim: 模组只补充动画必需且观察者实际缺少的状态，不将补充表现输入混作原版玩法事实。
- Rationale: 本地玩家与远端玩家可观察的信息不同，只补充真正缺失的输入能避免重复占用带宽与双份状态歧义，也不越过视觉功能的边界。

### BC.mod-projection-supplements-without-overwriting-gameplay

- Claim: 玩家状态默认复用游戏自身维护和分发的事实；模组需补充分发的服务端权威值必须源自服务端，不接受客户端自报替代。动画必需且游戏未提供的本地按键或操作状态可显式上报，经服务端校验后供其他观察者使用；不得虚构玩法事实，也不得将补充表现输入写回原版玩法状态。
