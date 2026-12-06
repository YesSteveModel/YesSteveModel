# animation-sampling

- Requirement: [REQ.evaluate-entity-animation](../requirements/req-evaluate-entity-animation.md#reqevaluate-entity-animation)
- Select: 动画输入来源、采样解耦与指令因果
- Needs:
  - 远端与本地补充输入: [DD.game-state-plus-mod-projection](player-state-sync.md#ddgame-state-plus-mod-projection)
  - 更换采样策略: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)

## DD.client-evaluates-visible-state

- Claim: 客户端结合可见游戏状态、服务端下发的非权威模组快照、本地输入、视角信息与模型程序求值动画；缺失远端数据时不得以伪造服务端玩法状态补齐。
- Rationale: 服务端无需承担逐骨骼动画求值开销，客户端天然拥有视角、本地输入与渲染采样上下文。

## DD.animation-sampling-is-separate-from-state-updates

- Claim: 动画呈现更新频率与网络到达频率解耦，可按对象与成本调节，且不改变游戏逻辑推进频率；调度优化必须保持受支持的插值、混合、控制器覆盖与逻辑因果语义，但不承诺逻辑动作次数与帧率无关。
- Rationale: 降低远处或低优先级对象的采样成本可提升整体可用性，但不能破坏创作者依赖的动画表现语义。

### BC.instruction-keyframes-preserve-causality

- Claim: 有效动画在同一周期内按播放顺序执行采样区间中的指令关键帧，每个指令帧只执行一次。循环跨界时先执行旧周期剩余指令，再执行落点周期截至采样点的指令；单次更新完全跳过的周期不补发指令；单次播放自然结束时执行本轮剩余指令。调度频率可影响实际执行的动作次数。
