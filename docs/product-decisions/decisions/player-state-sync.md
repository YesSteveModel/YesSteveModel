# player-state-sync

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: 观察者状态取得、best-effort、游戏事实与本地输入
- Needs:
  - 观察者主动限制本机表现: [DD.local-player-controls-presentation](../requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 输入校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)
  - 游戏事实保护: [CON.visual-only-scope](../shared.md#convisual-only-scope)

## DD.presentation-sync-is-best-effort

- Claim: 服务端与客户端及客户端之间的模型表现同步按观察范围分发，统一采用 best-effort。
- Rationale: 观察者延迟与采样时刻不同，同步仅服务视觉表现；快照加增量即可平衡体验与带宽成本。

### BC.tracking-snapshot-and-delta-sync

- Claim: 服务端保存合法状态不依赖是否存在观察者。新观察者先取当前同步范围的表现快照（不复制全部字段、不补发历史事件），随后沿追踪按 best-effort 接收增量与瞬时事件。

### BC.sync-drift-is-not-fatal

- Claim: 模型选择与动画状态尽力接近，允许延迟、乱序、遗漏与短时漂移；同步或发送失败不得阻塞渲染、tick，也不回滚服务端权威事实。

## DD.game-state-plus-mod-projection

- Claim: 仅补充动画必需且观察者缺少的状态，不将补充表现输入混作原版玩法事实。
- Rationale: 避免带宽浪费与双份状态歧义，守住纯视觉边界。

### BC.mod-projection-supplements-without-overwriting-gameplay

- Claim: 玩家状态默认复用游戏事实，需补发的服务端权威值不得由客户端自报替代；动画必需的本地操作可经服务端校验后供观察者使用，不得虚构或写回原版玩法状态。
