# 开发指南

本目录按开发阶段组织项目专属约定。通用文档规则见[文档治理规则](../documentation-rules.md)。

## 开发流程

改动前先查[产品决策](../product-decisions/README.md)与[架构入口](../architecture/README.md)，按需定向读源码核实缺口。已有结论前提未变时直接沿用：

1. **核对产品与标准**：确认上游承诺，遇产品语义冲突交由维护者拍板；涉及格式或协议查阅[标准](../standards/README.md)。
2. **明确契约与设计**：沿[设计指南](design.md)确定 seam 契约与方案取舍；涉及复杂跨模块协调机制时先看[复杂度地图](../complexity-map/README.md)。
3. **实现与验证**：按[实现指南](implementation.md)落地，维护代码契约与调用方，运行[验证边界](../verification/policy.md)对应的最小验证集。
4. **审查**：按[分层审查](review.md)逐层核对契约、设计、代码与验证覆盖范围。

### AI 协作与热路径分工

- **阶段切分**：复杂任务建议分阶段在独立会话推进（决策/契约 → 设计/实现 → 审查验收），通过任务文档传递结论；发现上游结论需调整时退回对应阶段确认，不擅自越权修改。
- **动画与渲染热路径**：性能、正确性与可维护性同等重要。允许在局部放宽非关键正确性换取性能，但不得触碰产品承诺和核心边界契约，且须提供实测依据并由人工确认取舍与验收。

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
| 构建命令与验证分层 | [构建指南](../build.md) / [验证边界](../verification/policy.md) |
