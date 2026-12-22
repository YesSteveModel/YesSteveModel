# 开发指南

本目录按开发阶段组织项目专属约定与工程建议。只有[产品决策](../product-decisions/README.md)、[标准](../standards/README.md)以及真实的内存安全、并发正确性与宿主线程/GL 物理后果属于硬约束；本目录中即便出现强烈措辞，也仅代表当前阶段推荐的工程做法而非永久禁令，重构或演进时可按实际收益调整并同步更新文档。通用文档规则与信息准入门槛见[文档治理规则](../documentation-rules.md)。

## 客户端实时路径必读

涉及动画与 Molang 运行时求值、视觉物理、渲染、GUI 模型展示、帧内调度或相关 native 实现时，每位参与者在设计、实施、审查或返工前须完整阅读[客户端帧执行模型](../architecture/client-frame.md)和[实时路径开发指南](client-frame.md)。纯离线资产处理、界面文案与布局调整不涉及这些执行路径时无需阅读。

## 开发流程

改动前先查[产品决策](../product-decisions/README.md)与[架构入口](../architecture/README.md)，按需定向读源码核实缺口。已有结论前提未变时直接沿用：

1. **核对产品与标准**：确认上游承诺，遇产品语义冲突交由维护者拍板；涉及格式或协议查阅[标准](../standards/README.md)。
2. **明确契约与设计**：沿[设计指南](design.md)确定 seam 契约与方案取舍；涉及复杂跨模块协调机制时先看[复杂度地图](../complexity-map/README.md)。
3. **实现与验证**：按[实现指南](implementation.md)落地，维护代码契约与调用方，运行[验证边界](../verification/policy.md)对应的最小验证集。
4. **审查**：按[分层审查](review.md)逐层核对契约、设计、代码与验证覆盖范围。

### AI 协作

复杂任务建议分阶段在独立会话推进（决策/契约 → 设计/实现 → 审查验收），通过任务文档传递结论；发现上游结论需调整时退回对应阶段确认，不擅自越权修改。

## 按任务索引

| 任务 | 入口 |
|---|---|
| 契约格式、资源/执行选型与设计取舍 | [设计指南](design.md) |
| 代码契约、Java 命名、保护边界与验证 | [实现指南](implementation.md) |
| 逐层审查与验收口径 | [分层审查](review.md) |
| Javadoc 代码契约语法参考 | [代码契约](code-contracts.md) |
| `UniBuffer`、JNI、事务回滚与并发基建 | [基建指南](infrastructure.md) |
| 系统与子系统架构契约 | [系统架构](../architecture/README.md) |
| 文档分层与维护检查 | [文档治理规则](../documentation-rules.md) / [架构文档维护](../architecture/documentation-rules.md) |
| 产品语义修改与仲裁 | [产品维护规则](../product-decisions/maintenance.md) |
| 本地 CPU 与 GPU 采集、重算和抓帧对应 | [渲染观测](render-trace.md) |
| 构建命令与验证分层 | [构建指南](../build.md) / [验证边界](../verification/policy.md) |
