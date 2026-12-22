# workload-budget

- Requirement: [REQ.preserve-gameplay-and-availability](../requirements/req-preserve-gameplay-and-availability.md#reqpreserve-gameplay-and-availability)
- Select: 主循环优先级、资产带宽让位与软性能目标
- Needs:
  - 设备表现分级: [DD.high-end-quality-with-basic-availability](device-quality.md#ddhigh-end-quality-with-basic-availability)
  - 内存耗尽边界: [BC.ordinary-failure-keeps-game-running](failure-isolation.md#bcordinary-failure-keeps-game-running)

## DD.main-loop-has-priority

- Claim: 模型加载、转换、求值、渲染与同步工作须服从游戏主循环优先级，不得将局部负载放大为全局卡顿。
- Rationale: 客户端帧率与服务端 tick 是全局共享体验，主线程阻塞或过量后台并发会拖垮主循环。

### BC.no-main-loop-starvation

- Claim: 正常模型工作不得阻塞主循环等待异步结果，也不得以无界主线程任务或过量后台并发挤占主循环；过载工作局部拒绝或降级，未就绪结果沿用既定呈现等待后续更新。不承诺任意用户内容的进程内存或求值耗时上界。

## DD.gameplay-traffic-precedes-asset-distribution

- Claim: 服务端资产分发须让位于玩法业务消息；带宽紧张时限流、延后或局部拒绝分发，宁可模型变慢也不影响游玩。此保护独立于 tick 耗时软指标。
- Rationale: 资产与玩法共享带宽，发送积压会把加载成本扩散为全服操作延迟。

## DD.performance-targets-guide-optimization

- Claim: 服务端规模与耗时指标仅为优化排序与演进评估的软目标，不构成硬服务保证，也不放宽失败隔离与数据保护。

| 场景 | 软目标 |
|---|---|
| 100 玩家以内 | 正常运作；重载并分发模型时平均 MSPT 增量 < 5 ms，lag spike <= 10 ms |
| 200 玩家 | 面向未来独立插件端的前瞻测试，不扩大当前平台承诺 |
