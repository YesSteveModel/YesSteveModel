# failure-isolation

- Requirement: [REQ.preserve-gameplay-and-availability](../requirements/req-preserve-gameplay-and-availability.md#reqpreserve-gameplay-and-availability)
- Select: 普通内容失败、数据保护、启动与渲染隔离
- Needs:
  - 会话或可选联动失败: [BC.version-failure-is-session-local](session-failure.md#bcversion-failure-is-session-local); [BC.incompatible-integration-is-optional](integration-risk.md#bcincompatible-integration-is-optional)
  - 来源保护与默认兜底: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly); [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline); [CON.default-failure-exception](../shared.md#condefault-failure-exception)

## DD.local-failure-degradation

- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation)
- Claim: 正常使用中的失败仅降级受影响的局部内容或功能，保留游戏主逻辑、启动流程、网络连接与共享渲染管线可用。
- Rationale: 单个模型或可选联动的价值不抵偿游戏崩溃、启动失败、断连或全局画面损坏，故障代价必须与失败对象相称。

### BC.ordinary-failure-keeps-game-running

- Claim: 普通模组错误不得造成游戏崩溃、阻断启动或主动终止正常连接，也不得破坏内存实时数据、磁盘存档或无关内容状态；内存耗尽（OOM）超出故障隔离与恢复承诺，不视作内容损坏。

### BC.render-failure-does-not-corrupt-scene

- Claim: 在 YSM 自身绘制准备与提交边界内，失败不得提交半完成输出、遗留污染状态或失效资源，不得影响其他实体或世界呈现；宿主渲染消费端自身抛出的异常直接向宿主传播，不纳入 YSM 降级或回滚职责。
