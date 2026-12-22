# model-fallback

- Requirement: [REQ.authoritative-model-lifecycle](../requirements/req-authoritative-model-lifecycle.md#reqauthoritative-model-lifecycle)
- Select: 分类降级、默认启动基线与恢复机会
- Needs:
  - 本地屏蔽生效时的最终呈现: [DD.local-player-controls-presentation](../requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 默认初始化或兜底自身失败: [CON.default-failure-exception](../shared.md#condefault-failure-exception)
  - 普通失败: [DD.local-failure-degradation](failure-isolation.md#ddlocal-failure-degradation)
  - 因访问限制降级或重试: [DD.selection-permission-is-separate-from-asset-access](model-authorization.md#ddselection-permission-is-separate-from-asset-access)
  - 仅缺必要动画: [DD.model-controller-overrides-builtins](bone-and-controller.md#ddmodel-controller-overrides-builtins)

## DD.default-model-is-reliability-baseline

- Claim: 普通严重错误按类别降级：humanoid 回退内置 default，projectile/vehicle 恢复宿主；默认内容在启动期建基线。
- Rationale: 外部内容可变，无法兜底；默认内容随 jar 内置并在启动期备齐，免去故障现场加载；投射物与载具保留宿主表现。

### BC.category-fallback-on-failure

- Claim: 严重错误阻断逻辑或渲染时，humanoid 降级为内置 default，projectile/vehicle 撤销替换并恢复宿主绘制，不得重复绘制、破坏无关内容或改写玩法状态与权威选择。

### BC.default-is-startup-ready-and-isolated

- Claim: 默认模型仅源于 jar 内嵌资源，启动期完成本侧所需准备与验证（服务端不承担纯客户端派生开销），随后常驻内存且运行期无磁盘/网络依赖，不受热加载、切目录、断网或缓存回收影响；其自身失败适用 [CON.default-failure-exception](../shared.md#condefault-failure-exception)。

## DD.degraded-presentation-can-recover

- Claim: 普通降级保留恢复机会，不永久停用后续替换。
- Rationale: 条件变化后故障可能消除，但重试须有新依据，避免消耗主循环。

### BC.degraded-replacement-can-recover

- Claim: 仅显式 retry/reload 或相关内容、权限、连接、宿主能力变化时才允许再次昂贵重试；切走切回、时间流逝或逐帧检查均不构成依据。重试服从当前权限，失败保持原降级且不阻塞主循环。
