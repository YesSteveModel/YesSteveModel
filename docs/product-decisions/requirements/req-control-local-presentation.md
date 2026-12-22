# REQ.control-local-presentation

- Claim: 玩家能够在自己的客户端屏蔽妨碍正常游玩的模型替换，并调节模型音效，保留正常游戏所需的原版视听体验。
- Decision-status: Complete
- Motivation: [SCN.model-content-obstructs-play](#scnmodel-content-obstructs-play)
- Constraints: [CON.visual-only-scope](../shared.md#convisual-only-scope); [CON.normal-use-isolation](../shared.md#connormal-use-isolation)
- Needs:
  - 多人模式模型选择与访问: [DD.selection-permission-is-separate-from-asset-access](../decisions/model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 恢复替换后模型不可用: [DD.default-model-is-reliability-baseline](../decisions/model-fallback.md#dddefault-model-is-reliability-baseline)
  - 模型声音触发: [DD.model-sounds-are-observable-content](../decisions/model-sound.md#ddmodel-sounds-are-observable-content)

## SCN.model-content-obstructs-play

- Claim: 自身或其他玩家的模型、第一人称手臂可能遮挡视野，模型声音也可能干扰游戏；即使内容没有技术错误，玩家仍需主动控制这些影响。
- Motivation: [PG.preserve-host-gameplay](../shared.md#pgpreserve-host-gameplay)

## DD.local-player-controls-presentation

- Claim: 玩家可主动限制本机的模型替换与音效；本地控制优先于模型呈现意图与联机共享展示，无需证明内容有误。
- Rationale: 模型表现不能妨碍正常游玩，而遮挡与声音干扰因人而异；本地直接回退原版即可处理主要干扰，无需内容审核或服务端批准。

### BC.blocked-models-restore-vanilla-presentation

- Claim: 客户端提供下表控制项。启用后撤销对应替换并恢复原版表现（不使实体隐身，也不用内置 `default` 替代）；随时可撤销，所有适用屏蔽解除后按当前有效选择和访问权限恢复（不可用时按普通故障降级）。

| 控制范围 | 生效结果 |
|---|---|
| 自身玩家模型 | 本机自身恢复原版外观及原版第一人称手臂。 |
| 自身第一人称手臂 | 独立恢复原版第一人称手臂，不屏蔽第三人称主体模型。 |
| 其他玩家模型 | 本机看到的其他玩家统一恢复原版外观。 |
| 指定玩家模型 | 本机指定玩家恢复原版外观；其切换模型不能绕过针对本人的屏蔽。 |

### BC.local-controls-do-not-change-shared-state

- Claim: 本地屏蔽仅影响本机呈现，不修改服务端选择、他人画面或实体玩法状态；服务端授权、切模或故障恢复均不得绕过仍在生效的屏蔽，屏蔽也不改写模型内容。

### BC.model-audio-volume-is-user-controlled

- Claim: 玩家可独立调低模型动画或脚本触发音效的本地音量直至静音，不影响无关原版或其他声音，也不影响其他客户端播放结果。
