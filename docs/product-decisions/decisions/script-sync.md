# script-sync

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: roaming 累积状态、`ysm.sync` 瞬时事件
- Needs:
  - 同步范围与漂移: [DD.presentation-sync-is-best-effort](player-state-sync.md#ddpresentation-sync-is-best-effort)
  - 服务端校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)

## DD.script-selects-sync-values

- Claim: 模型创作者显式区分并声明需要同步的瞬时事件（`ysm.sync`）与累积状态（roaming）；YSM 不自动推断脚本内存语义，也不承诺恢复创作者未声明的状态。
- Rationale: 随机数等脚本结果是否需要保留取决于作品自身设计。由创作者声明同步边界，既避免猜测任意脚本状态，也不必将全部动画执行变成强同步系统。

### BC.script-sync-goes-through-server

- Claim: `ysm.sync` 瞬时事件在联机模式下由本地玩家尽力上报，经服务端校验后按 best-effort 转发给当前观察者。服务端不保存事件历史，不提供确认重试、持久化或跨重连/重追踪重放。远端已接纳选择但模型尚未就绪时，可在有限容量内暂存事件并在模型就绪后按与 roaming 的交错顺序消费；选择失效、容量不足或模型无处理器时直接丢弃。

### BC.roaming-carries-accumulated-state

- Claim: 需要累积并供后续观察者获取的同步值由 roaming 变量承担：新观察者通过快照取得当前状态，后续变化按 best-effort 分发并受服务端校验。服务端仅维护当前选择对应的状态，不保存历史；已声明变量始终具有明确的默认零值。

### BC.only-local-player-roaming-persists

- Claim: 每个客户端按模型脚本推进当前实体的 roaming，但仅本地玩家的合法写入按玩家与完整发布身份在客户端本地持久保存，并独立尽力上报（intrinsic `default` 与同源普通模型各自独立记录）。其他实体的本地写入既不反向同步，也不跨实例持久保留，且可被服务端后续状态覆盖。
- Claim: 本地持久化读写失败不阻断已生效的本地表现或上报机会：查询失败时以临时零基线继续运行并暂停持久写入，不覆盖磁盘已有记录，换模后重新查询；显式 clear 独立清除当前状态与持久记录，此后真实变化恢复保存。
