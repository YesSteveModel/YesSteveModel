# model-distribution

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: 按需验证与分发、已有内容复用
- Needs:
  - 失败降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline); [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 身份与权限: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities); [DD.selection-permission-is-separate-from-asset-access](model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 流量预算: [DD.gameplay-traffic-precedes-asset-distribution](workload-budget.md#ddgameplay-traffic-precedes-asset-distribution)

## DD.catalog-before-model-body

- Claim: 先取描述再按需获取并验证目标依赖，不为无关模型与目标付出下载成本。
- Rationale: 目录规模远超单次游玩需求，排除全量分发；先获描述不免除后续校验。

### BC.on-demand-target-distribution

- Claim: 入服与浏览不下载全部完整模型；获准后仅按需获取当前目标必需依赖，不连带无关目标，未获准内容不得借补齐依赖取得。

### BC.verify-consumed-content-and-degrade-locally

- Claim: 描述可用不代表资产有效，投入使用的内容须经完整性与解码校验；普通模型校验失败时局部降级，不升级为游戏故障。

## DD.reuse-content-before-downloading

- Claim: 满足身份与校验的已有资产优先复用，以减少重复分发。
- Rationale: 重连、切实例或本地已有同源模型时避免重复传输，但本地内容不替代当前授权。

### BC.reuse-verified-content-without-bypassing-policy

- Claim: 客户端在用户范围内复用已验证缓存，本地有同源模型时直接激活；缓存与本地内容不带跨会话授权，可见性、访问与选择权仍由当前会话裁决。
