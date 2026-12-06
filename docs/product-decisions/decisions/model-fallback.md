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

- Claim: 普通严重错误按目标类别降级：humanoid 使用内置 default，projectile 与 vehicle 恢复宿主；默认内容在启动期即建立可靠基线。
- Rationale: 外部内容可能变动或尚未取得，无法承担兜底职责。默认内容随模组 jar 提供并在启动阶段准备完毕，避免故障现场依赖外部加载；投射物与载具则保留宿主表现，不套用默认人形。

### BC.category-fallback-on-failure

- Claim: 当普通模型的严重错误阻断 humanoid 目标的模型逻辑或渲染时，受影响实体降级为内置 default 模型；当 projectile 或 vehicle 渲染失败时，直接撤销其视觉替换并恢复宿主绘制。上述降级均不得重复绘制、破坏其他内容，也不得改写玩家的玩法状态或服务端权威选择。

### BC.default-is-startup-ready-and-isolated

- Claim: 默认模型以模组 jar 内嵌资源作为唯一内容来源，必须在启动阶段完成本侧职责所需的全部准备与可用性验证（客户端准备好默认渲染兜底，服务端仅准备自身所需的只读默认内容，不承担仅供客户端的派生开销）。准备完成后，默认模型常驻内存，运行期加载与绑定不再依赖磁盘或网络。

普通模型热加载、目录切换、网络中断与缓存回收均不得替换、修改或撤走默认模型资产。默认模型初始化失败或兜底本身失败适用 [CON.default-failure-exception](../shared.md#condefault-failure-exception)。

## DD.degraded-presentation-can-recover

- Claim: 普通降级保留恢复自定义表现的机会，不会永久停用后续替换。
- Rationale: 切换模型或失败相关条件变化后，故障可能已消除；但重新尝试必须有明确新依据，不能让已知失败持续消耗主循环资源。

### BC.degraded-replacement-can-recover

- Claim: 普通降级后，只有显式触发 retry 或 reload，或者与失败相关的内容、权限、连接或宿主能力发生变化，才恢复发起昂贵重试的资格；单纯切走再切回、时间流逝或逐帧检查均不构成新依据。重试仍服从当前访问权限，再次失败时保留已建立的默认模型或宿主表现，既不保证恢复成功，也不得阻塞游戏主循环。
