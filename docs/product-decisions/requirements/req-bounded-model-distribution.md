# REQ.bounded-model-distribution

- Claim: 服务端或联机主机添加的模型按权限规则供游戏内玩家选择和呈现，玩家能看到自己与附近其他玩家的模型或约定的降级表现，并以可承受的资源成本尽力同步选择与动画状态。
- Decision-status: Complete
- Motivation: [SCN.large-model-catalog](#scnlarge-model-catalog)
- Constraints: [CON.client-input-untrusted](../shared.md#conclient-input-untrusted); [CON.normal-use-isolation](../shared.md#connormal-use-isolation)

## SCN.large-model-catalog

- Claim: 服务端已有数千模型的使用规模，单个玩家一次游戏实际需要的模型和目标只是目录的一部分。
- Motivation: [PG.shared-multiplayer-presentation](../shared.md#pgshared-multiplayer-presentation)

## DD.session-scopes-remote-state

- Needs:
  - 会话失败: [DD.local-failure-degradation](../decisions/failure-isolation.md#ddlocal-failure-degradation)
- Claim: 一次联机会话中的目录、授权、模型选择和玩家状态，不得跨会话成为另一连接的事实。
- Rationale: 玩家更换服务器或重新连接后，内容和权限可能已经不同；旧会话的迟到通知或资产结果，不能改写新环境中的选择与表现。

### BC.connection-scopes-session-work

- Claim: 会话结束或连接替换后，旧会话的迟到消息与工作结果不得写入新会话的目录、选择、授权或玩家状态。

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| 按需验证与分发、已有内容复用 | 先获取模型描述再按需获取并验证目标依赖；满足身份与验证要求的本地或缓存资产优先复用，但不绕过当前授权 | [model-distribution](../decisions/model-distribution.md) |
| 选择、资产与展示权限、`RESTRICTED_AUTH`、管理例外、请求时授权 | 服务端裁定权威选择；选择权与资产访问权分离（`RESTRICTED_AUTH` 下缩窄为展示信息，管理员显式 `gen-preview` 例外）；请求在接纳时授权且已接纳传输保持稳定 | [model-authorization](../decisions/model-authorization.md) |
| 观察者状态取得、best-effort、游戏事实与本地输入 | 观察者先取快照再按追踪接收 best-effort 增量；仅补充动画必需的缺失输入，不写回原版玩法事实 | [player-state-sync](../decisions/player-state-sync.md) |
| roaming 累积状态、`ysm.sync` 瞬时事件 | 创作者显式区分并声明需要同步的累积状态（roaming）与瞬时事件（`ysm.sync`），均经服务端校验并按 best-effort 分发 | [script-sync](../decisions/script-sync.md) |
| unstable 与 stable 协议兼容边界及连接保留 | unstable 阶段要求两端同版本同构建，stable 后不刻意破坏但不为旧版刻意维护兼容，协议失败不断开 Minecraft 连接 | [session-failure](../decisions/session-failure.md) |

## Uses

- [DD.gameplay-traffic-precedes-asset-distribution — 资产分发与 gameplay 消息竞争](../decisions/workload-budget.md#ddgameplay-traffic-precedes-asset-distribution)
- [DD.local-player-controls-presentation — 观察者控制本机呈现](req-control-local-presentation.md#ddlocal-player-controls-presentation)
- [DD.mod-and-model-licenses-are-independent — 联机权限与作品许可的区别](req-understand-content-rights.md#ddmod-and-model-licenses-are-independent)
- [DD.visible-creator-attribution — 分享保留来源署名](../decisions/selection-and-attribution.md#ddvisible-creator-attribution)
