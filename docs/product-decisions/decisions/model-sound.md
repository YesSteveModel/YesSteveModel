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

- Claim: 播放条件满足时，有效声音资源按本地音效设置播放（用户调低音量或静音不属于语义丢失，资源或播放异常按局部隔离处理）。
- GUI 预览仅在鼠标悬停、键盘选中卡片或用户显式选择预览动画时接纳模型声音（覆盖关键帧、控制器状态与脚本触发）；失去交互资格时立即取消该预览待播与在播声音，后台预览及预览图生成保持静音。
- 循环跨界或单次播放自然结束时，停止该动画作用域内的声音并跳过本轮剩余声音关键帧（循环从落点周期继续消费；尾部指令仍按动画采样因果执行）。
