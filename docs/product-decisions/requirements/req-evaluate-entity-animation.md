# REQ.evaluate-entity-animation

- Claim: 玩家在本地与联机环境中应看到模型按受支持的动画、控制器、脚本和可用游戏状态运动，并听到模型声明触发的声音；替换原版动画系统后仍提供应有的动作能力。
- Decision-status: Complete
- Motivation: [PG.model-replacement](../shared.md#pgmodel-replacement); [PG.shared-multiplayer-presentation](../shared.md#pgshared-multiplayer-presentation); [SCN.replacement-breaks-dependent-content](../shared.md#scnreplacement-breaks-dependent-content)
- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation)

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| 层级姿态与可覆盖复用的动作基线 | 动画经层级骨骼变换驱动几何体（仅继承姿态）；YSM 提供可覆盖与借用的基础动作和默认动画，由创作者负责艺术适配 | [bone-and-controller](../decisions/bone-and-controller.md) |
| 动画输入来源、采样解耦与指令因果 | 客户端基于可见状态与模型程序求值动画；呈现更新可按对象与成本解耦，保持受支持语义与指令顺序，不承诺动作次数帧率无关 | [animation-sampling](../decisions/animation-sampling.md) |
| 动画与脚本的声音触发及播放义务 | 模型声明的声音按受支持触发语义播放并服从本地音效控制；GUI 预览仅在交互聚焦时发声，循环跨界与单次结束停止作用域声音 | [model-sound](../decisions/model-sound.md) |
| 实体状态隔离、多 pass 副作用去重与单动画失败 | 动画可变状态按实体隔离；重复观察或渲染 pass 不重放已发生的副作用，已发出的动作不回滚；单动画失败局部隔离 | [animation-isolation](../decisions/animation-isolation.md) |

## Uses

- [DD.local-player-controls-presentation — 本地模型与音效控制](req-control-local-presentation.md#ddlocal-player-controls-presentation)
- [DD.local-failure-degradation — 将失败限制在受影响的模组能力](../decisions/failure-isolation.md#ddlocal-failure-degradation)
