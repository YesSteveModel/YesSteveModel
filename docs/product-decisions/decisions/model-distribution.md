# model-distribution

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: 按需验证与分发、已有内容复用
- Needs:
  - 失败降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline); [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 身份与权限: [DD.model-and-representation-identities](model-identity.md#ddmodel-and-representation-identities); [DD.selection-permission-is-separate-from-asset-access](model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 流量预算: [DD.gameplay-traffic-precedes-asset-distribution](workload-budget.md#ddgameplay-traffic-precedes-asset-distribution)

## DD.catalog-before-model-body

- Claim: 玩家先获取模型描述，再按需获取并验证目标依赖，不为无关模型与目标付出下载成本。
- Rationale: 数千模型目录远大于单次游玩需求，入服全量分发被明确排除；先拿到描述也不能跳过后续内容校验。

### BC.on-demand-target-distribution

- Claim: 入服与浏览列表不下载全部完整模型；目录可用不代表已加载或常驻内存。获准后仅直接定位并获取当前目标必需依赖（不含无关目标资产，声音尾块仅在播放需要时获取），未获准内容不得借补齐依赖顺带取得。

### BC.verify-consumed-content-and-degrade-locally

- Claim: 描述校验通过不代表未取得资产有效；所有投入使用的资产均须通过完整性与解码验证。普通模型后续验证失败时局部降级（回退默认模型或宿主渲染），不升级为游戏故障。

## DD.reuse-content-before-downloading

- Claim: 满足身份与验证要求的已有资产优先复用，以减少重复分发。
- Rationale: 带宽宝贵，重连、切换实例或已装同源模型时不应重复传输；但本地已有内容不构成当前会话授权。

### BC.reuse-verified-content-without-bypassing-policy

- Claim: 客户端在系统用户范围内复用已验证远端缓存，并在本地目录有同源模型时直接本地激活。缓存与本地模型不携带跨会话授权，可见性、访问权与选择权仍由当前会话策略判定。
