# session-failure

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: unstable 与 stable 协议兼容边界、Minecraft 连接保留
- Needs:
  - 目标分类降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)
  - 游戏连接与错误隔离: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 区分协议互通与作品语义兼容: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)

## DD.protocol-compatibility-has-bounded-cost

- Claim: 服务端与客户端模组版本的网络互通，在 unstable 阶段要求两端安装同一版本的同一构建；进入 stable 阶段后仅承诺不刻意打破已有兼容，不承诺为旧版本刻意维护兼容。
- Rationale: 服务端与客户端随同一发布制品配套演进，两端使用同一版本即可获得配套实现；跨模组版本的旧协议适配与混用恢复会持续推高维护与验证成本。

### BC.unstable-protocol-requires-matched-builds

- Claim: unstable 阶段两端必须安装同一模组版本的同一构建，版本兼容判断服从[开发版限定符精确匹配](../requirements/req-preserve-model-semantics.md#bcdevelopment-version-qualifiers-are-exact)。不匹配时拒绝建立模型会话，不猜测旧版本语义，且按本包的游戏连接保留契约降级。

### BC.stable-protocol-avoids-deliberate-breakage

- Horizon: future
- Claim: 进入 stable 阶段后，演进不刻意破坏既有的双端网络互通，但不承诺刻意维持、适配或恢复旧版本配对，也不保证任意不同版本都能联机。该边界仅约束网络互通，不放宽已明确支持的模型可观察语义。

### BC.version-failure-is-session-local

- Decision: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
- Claim: 模型会话的版本校验或完整会话验证失败后，客户端按目标类别回退到默认模型或宿主表现继续游戏，不主动断开 Minecraft 连接。
