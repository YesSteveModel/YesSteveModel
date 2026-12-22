# model-sound

- Requirement: [REQ.evaluate-entity-animation](../requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)
- Select: 动画与脚本声音触发及播放义务
- Needs:
  - 玩家调节或静音模型音效: [BC.model-audio-volume-is-user-controlled](../requirements/req-control-local-presentation.md#bcmodel-audio-volume-is-user-controlled)
  - 声音资产取得: [DD.catalog-before-model-body](model-distribution.md#ddcatalog-before-model-body)
  - 播放条件副作用: [DD.render-observation-does-not-repeat-actions](animation-isolation.md#ddrender-observation-does-not-repeat-actions)
  - 历史模型声音: [DD.semantic-freeze-at-export](../requirements/req-preserve-model-semantics.md#ddsemantic-freeze-at-export)

## DD.model-sounds-are-observable-content

- Claim: 模型声明的声音必须按受支持的动画或脚本触发语义在游戏中播放，实际可听结果服从玩家的本地音效控制。
- Rationale: 声音是模型作品表达的组成部分，应与几何和动画一样作为可观察行为得到保障。

### BC.model-sound-triggers-play-audio

- Claim: 播放条件满足时，有效声音资源按本地音效设置播放（用户调低音量或静音不属于语义丢失，资源或播放异常按局部隔离处理）；非交互的后台预览与预览图生成保持静音。
