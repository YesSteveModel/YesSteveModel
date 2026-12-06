# failure-isolation

- Requirement: [REQ.preserve-gameplay-and-availability](../requirements/req-preserve-gameplay-and-availability.md#reqpreserve-gameplay-and-availability)
- Select: 普通内容失败、数据保护、启动与渲染隔离
- Needs:
  - 模型会话版本或验证失败: [BC.version-failure-is-session-local](session-failure.md#bcversion-failure-is-session-local)
  - 可选联动降级或人工例外: [BC.incompatible-integration-is-optional](integration-risk.md#bcincompatible-integration-is-optional)
  - 本地来源或缓存失败: [DD.user-model-sources-are-readonly](artifact-storage.md#dduser-model-sources-are-readonly)
  - 目标呈现降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)
  - 默认兜底本身失败: [CON.default-failure-exception](../shared.md#condefault-failure-exception)

## DD.local-failure-degradation

- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation)
- Claim: 正常使用中的失败仅降级受影响的局部内容或功能，保留游戏主逻辑、启动流程、网络连接与共享渲染管线可用；宿主渲染消费端自身抛出的异常不属于 YSM 的降级职责。
- Rationale: 单个模型或可选联动的价值不抵偿整场游戏崩溃、启动失败、断连或全局画面损坏，故障代价必须与失败对象相称。

### BC.ordinary-failure-keeps-game-running

- Claim: 普通模组错误不得造成游戏崩溃、阻断启动阶段或主动终止正常连接，也不得破坏内存中的游戏实时数据、磁盘存档或无关内容状态。
- 内存耗尽（OOM）超出模组的恢复承诺：不为 OOM 单独约定传播路径、切换模型或维持游戏可用性，仅按常规退出与资源归还处理；内容损坏与重建资格仍以可识别的内容错误为依据。

### BC.render-failure-does-not-corrupt-scene

- Claim: 在 YSM 自身可控的渲染准备与提交边界内，失败不得提交半完成输出，也不得遗留污染后续绘制的渲染状态或失效资源；降级不得导致其他实体或世界整体呈现出错。
- 当宿主渲染消费端在接收绘制输出时自身抛出异常，YSM 直接向宿主传播该异常——不捕获吞掉、不转为模型替换失败或降级、也不承诺对宿主消费端执行事务回滚或在异常后继续渲染。
