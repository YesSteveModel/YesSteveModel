# trust-boundaries

- Requirement: [REQ.preserve-gameplay-and-availability](../requirements/req-preserve-gameplay-and-availability.md#reqpreserve-gameplay-and-availability)
- Select: 客户端输入前置校验与可信服务端底线

## DD.validate-client-before-effect

- Constraints: [CON.client-input-untrusted](../shared.md#conclient-input-untrusted)
- Claim: 服务端必须在修改权威状态或投入无界资源前，对客户端输入完成与其作用相称的结构、边界、身份、权限与上下文校验；非法请求不得产生业务效果，也不得在拒绝前造成无界资源占用或影响其他玩家。
- 主动选模为原子生效：模型、纹理、权限与完整初始状态全部合法才会生效，且服务端拒绝已被覆盖的旧选择迟到报告。
- Rationale: 客户端只能请求获准操作而不能自充权威；状态变更或资源已投入后再拒绝无法隔离非法输入的影响。

## DD.trusted-server-with-capability-floor

- Constraints: [CON.server-trust-has-hard-limits](../shared.md#conserver-trust-has-hard-limits)
- Claim: 客户端按可信服务端处理普通模型业务（不以对抗恶意服务端作为默认模型），但任何模型、脚本、媒体或网络内容均不得泄露玩家凭据等高敏感数据，也不得让处理风险逸出游戏进程。
- 服务端不提供任意脚本/表达式源码执行命令或专用源码下发通道；脚本求值仅在客户端本地基于模型自带定义执行，跨端仅保留受约束的状态同步与表单交互机制。
- Rationale: 常规联机依赖服务端裁决与分发，全面防御恶意服务端成本过高；但凭据保护、进程隔离与禁止远端任意源码下发是不可交易的安全底线。
