# script-sync

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: roaming 累积状态、`ysm.sync` 瞬时事件
- Needs:
  - 同步范围与漂移: [DD.presentation-sync-is-best-effort](player-state-sync.md#ddpresentation-sync-is-best-effort)
  - 服务端校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)

## DD.script-selects-sync-values

- Claim: 模型创作者显式区分并声明需要同步的瞬时事件（`ysm.sync`）与累积状态（roaming）；YSM 不自动推断脚本内存语义，也不承诺恢复创作者未声明的状态。
- Rationale: 随机数等脚本结果是否需要保留取决于作品设计；由创作者声明同步边界，既避免猜测任意脚本状态，也不必将动画执行变成强同步系统。

### BC.script-sync-goes-through-server

- Claim: 联机时本地玩家通过 `ysm.sync` 上报瞬时事件及其数据，经服务端校验后按 best-effort 转发给当前观察者；该机制不保存事件历史，也不承诺确认重试、持久化或向新观察者重放旧事件。

### BC.roaming-carries-accumulated-state

- Claim: 需要累积并供后续观察者取得的同步值由 roaming 变量承担：新观察者通过快照取得当前状态，后续变化经服务端校验按 best-effort 分发；已声明变量具有明确默认零值，服务端仅维护当前选择对应的状态。

### BC.only-local-player-roaming-persists

- Claim: 仅本地玩家的合法 roaming 写入按玩家与模型身份在客户端本地持久保存并独立尽力上报，其他实体的本地写入不反向同步、不持久保留且可被服务端后续状态覆盖。本地持久化读写失败仅影响落盘，不阻断当前表现与上报，也不覆写已有记录。
