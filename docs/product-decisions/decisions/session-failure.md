# session-failure

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: unstable 与 stable 协议兼容边界、Minecraft 连接保留
- Needs:
  - 目标分类降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)
  - 游戏连接与错误隔离: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 区分协议互通与作品语义兼容: [DD.explicit-support-is-stable](../requirements/req-preserve-model-semantics.md#ddexplicit-support-is-stable)

## DD.protocol-compatibility-has-bounded-cost

- Claim: unstable 阶段要求双端同版本同构建；stable 阶段不刻意破坏已有互通，不为旧版刻意维护兼容。
- Rationale: 双端随同一制品配套演进，跨版本旧协议适配会持续推高维护与验证成本。

### BC.unstable-protocol-requires-matched-builds

- Claim: unstable 阶段双端须同版本同构建（服从[开发版限定符精确匹配](../requirements/req-preserve-model-semantics.md#bcdevelopment-version-qualifiers-are-exact)）；不匹配时拒绝模型会话并按连接保留契约降级。

### BC.stable-protocol-avoids-deliberate-breakage

- Horizon: future
- Claim: stable 阶段不刻意破坏既有双端互通，但不承诺适配旧版或保证任意跨版本联机；该边界不放宽已支持的模型语义。

### BC.version-failure-is-session-local

- Decision: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
- Claim: 会话版本或完整性校验失败后，客户端按目标类别回退默认模型或宿主表现，不断开 Minecraft 连接。
