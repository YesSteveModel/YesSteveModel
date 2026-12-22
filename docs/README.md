# 文档入口

- [产品决策](product-decisions/README.md)是其声明范围内产品目标、需求、业务约束、领域决策、理由与行为契约的 Root Authority。
- [标准](standards/README.md)及随文发布的 Schema 定义公开格式、wire 编码、通信协议与一致性要求。
- [架构](architecture/README.md)说明当前模块职责、跨边界契约、设计取舍及理由。[模型兼容与容器语义冻结](architecture/asset-pipeline/model-compatibility.md)属于架构专题；尚未落地的设计差异记录在状态页中。

> **阅读权威分级**：只有 [产品决策](product-decisions/README.md) 与 [标准](standards/README.md)（以及真实的内存安全、并发正确性与宿主线程/GL 物理后果）构成不可突破的硬约束。其余文档树中即便残留“必须/不得/禁止”等强烈措辞，也仅代表当前实现的协作前提或一般工程建议，而非永久兼容基线；重构时可连带调整对应机制与文档，无需为迎合既有措辞添加防御性代码或绕路包装。
- [开发指南](development/README.md)约定开发与维护流程；[构建指南](build.md)、[基建指南](development/infrastructure.md)和[扩展模组兼容性检测](extension-compatibility.md)提供构建方式、现有基础设施的使用契约以及第三方接入要求。
- [当前 ABI 版本](abi/current.md)列出各全局 ABI 的版本定义与覆盖范围；[ABI 维护规则](abi/maintenance.md)说明版本迭代方式与兼容门禁，用于落实产品兼容性决策。
- [复杂度地图](complexity-map/README.md)梳理复杂协调机制的因果关系、维护成本与简化机会。
- [验证](verification/policy.md)说明验证方法及结论边界，专题包含[资源诊断](verification/resource-diagnostics.md)与[实体动画所有权验证](verification/entity-animation-ownership.md)；[状态](status/support-and-verification.md)基于可复现的实现行为和验证结果，说明当前已支持的能力与已知缺口。
- [术语表](glossary.md)统一项目专有名称和释义。
- [迁移概览](migration-overview.md)说明重构背景与演进方向。
- 变更说明（面向外部受众）：
  - [面向玩家](snapshot-release-notes/players.md)
  - [面向服务器管理员](snapshot-release-notes/server-admins.md)
  - [面向创作者](snapshot-release-notes/creators.md)
  - [旧模型的来源版本与 2.x 兼容规则](snapshot-release-notes/legacy-origin-ver.md)
  - [模型特效与后处理配置教程（面向创作者）](snapshot-release-notes/vfx-guide.md)
  - [世界预设与本机掩码的交接](architecture/rendering/effects-pipeline.md#多人轮廓)
  - [视觉物理配置教程（面向创作者）](snapshot-release-notes/physics-guide.md)
  - [视觉物理录制与离线诊断（面向 AI 与排错）](snapshot-release-notes/physics-recording.md)
  - [面向附属模组与联动开发者](snapshot-release-notes/addon-developers.md)
- [文档治理规则](documentation-rules.md)定义整棵文档树的内容取舍、维护流程、写作约定与检查要求；架构文档的专用规则另见[架构文档维护](architecture/documentation-rules.md)。

按问题选择入口：

| 要回答的问题 | 入口 |
|---|---|
| 产品为什么这样工作、应该保证什么 | [产品决策](product-decisions/README.md)（Root Authority） |
| 公共格式、Schema、wire 与一致性要求 | [独立标准](standards/README.md) |
| 系统划分、主数据流及子系统设计 | [系统架构](architecture/README.md) / [架构文档维护](architecture/documentation-rules.md) |
| 如何开发、使用和维护跨边界的架构与代码契约 | [开发指南](development/README.md) |
| 启动、作用域、线程交接与关闭 | [运行设计](architecture/runtime/overview.md) |
| 连接替换、旧安装保留、音频寿命和物理回收 | [按问题定位](architecture/README.md#按问题定位) |
| 已实现、已验证和仍有缺口的范围 | [当前支持状态](status/support-and-verification.md) |
| 某个复杂机制为何存在、如何降低复杂度 | [复杂度地图](complexity-map/README.md) |
| 如何解读验证范围和结果 | [验证边界](verification/policy.md) |
| 如何判断特效首显延迟、宿主覆盖范围和遮挡限制 | [从准备到首绘](development/render-trace.md#从准备到首绘) · [实机覆盖](status/support-and-verification.md) · [世界特效限制](status/known-issues/rendering.md#世界特效) |
| 如何读取 GPU 区间与抓帧复核 | [渲染观测](development/render-trace.md) |
| 快照版相比旧版有哪些可感知变化 | [玩家篇](snapshot-release-notes/players.md) / [服务器管理员篇](snapshot-release-notes/server-admins.md) / [创作者篇](snapshot-release-notes/creators.md) / [附属模组开发者篇](snapshot-release-notes/addon-developers.md) |
| 如何编写、维护和检查文档 | [文档治理规则](documentation-rules.md) |
