# REQ.create-and-select-models

- Claim: 玩家与创作者必须能添加、热加载、浏览、选择和调试自定义模型；在使用模型时，也能看到由模组处理流程保护的来源创作者署名。
- Decision-status: Complete
- Motivation: [PG.creator-controlled-content](../shared.md#pgcreator-controlled-content)

## DD.creator-debug-feedback

- Needs:
  - 调试失败或副作用: [CON.normal-use-isolation](../shared.md#connormal-use-isolation)
  - 模型迭代后使用: [DD.single-current-catalog](../decisions/catalog-publication.md#ddsingle-current-catalog)
- Claim: 模组提供游戏内模型与动画调试能力，供创作者验证作品的实际表现。
- Rationale: 模型组合了骨骼、动画、控制器与游戏状态，仅看源文件不足以定位游戏内表现问题；直接观察与反馈能缩短迭代周期。

### BC.debug-model-and-animation

- Claim: 创作者能够在游戏中调试模型与动画，并获得足以定位内容问题的反馈：客户端日志窗在可见时显示本端跟踪、严重错误与当前调试提示，显隐可由作者手动控制（进入动画调试时临时显示，退出后恢复手动设置）；显式命令结果回复执行者，实时变量继续在调试面板中展示。调试能力不突破游戏数据与无关玩法的保护边界。

## Select

| 任务涉及 | 核心决策结论（DD 摘要） | 决策包 |
|---|---|---|
| Blockbench 创作体系、添加模型与热加载 | 采用基岩版体素几何、Molang、动画与控制器创作体系；支持逻辑来源链接并在游戏进程内显式热加载 | [authoring-input-and-reload](../decisions/authoring-input-and-reload.md) |
| GUI 模型选择、作者姿态保护、缺图指引与创作者署名 | 面向普通玩家提供 GUI 选择、本地偏好记忆、姿态保护与缺图分级指引；来源创作者署名全链路保留且以输入声明为界 | [selection-and-attribution](../decisions/selection-and-attribution.md) |
