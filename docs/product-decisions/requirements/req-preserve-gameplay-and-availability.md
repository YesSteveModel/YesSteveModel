# REQ.preserve-gameplay-and-availability

- Claim: 玩家、服主和同环境模组必须能在 YSM 的普通内容处理、网络分发或联动功能运行及出错时继续正常游戏。平台范围与设备可用性边界见 [REQ.platform-availability](req-platform-availability.md)。
- Decision-status: Complete
- Motivation: [SCN.ordinary-mod-failure](#scnordinary-mod-failure)
- Constraints: [CON.client-input-untrusted](../shared.md#conclient-input-untrusted); [CON.normal-use-isolation](../shared.md#connormal-use-isolation); [CON.server-trust-has-hard-limits](../shared.md#conserver-trust-has-hard-limits); [CON.visual-only-scope](../shared.md#convisual-only-scope)

## SCN.ordinary-mod-failure

- Claim: 添加有问题的自定义模型、热加载、联网失败和可选联动版本不匹配属于需要隔离失败的日常使用场景；正常模型资产分发也会与游戏业务竞争网络资源。
- Motivation: [PG.preserve-host-gameplay](../shared.md#pgpreserve-host-gameplay)

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| 普通内容失败、数据保护、启动与渲染隔离 | 正常使用失败局部降级并保护游戏运行与数据；OOM 与宿主渲染消费端自身异常不属于模组恢复或回滚职责 | [failure-isolation](../decisions/failure-isolation.md) |
| 主循环优先级、资产带宽让位与软性能目标 | 模型工作不饿死主循环（客户端非音频与表达式编译不设人工字节/AST 额度），资产分发让位于玩法流量，性能指标仅作优化软目标 | [workload-budget](../decisions/workload-budget.md) |
| 可选联动降级、侵入范围与人工例外 | 可选联动不兼容不阻断启动；对其他游戏内容的显式取代或不可安全降级的高风险侵入须经人工裁决并记录完整依据 | [integration-risk](../decisions/integration-risk.md) |
| 客户端输入前置校验与可信服务端底线 | 客户端输入须先通过相称校验方能生效（选模原子且拒旧）；常规业务信任服务端，但严禁泄露高敏感数据、逸出进程或下发任意源码执行 | [trust-boundaries](../decisions/trust-boundaries.md) |
