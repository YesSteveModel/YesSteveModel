# REQ.render-model-consistently

- Claim: 替换模型须按受支持的几何、纹理与动画语义呈现，并保留理解游戏状态所需的原版视觉内容。
- Decision-status: Complete
- Motivation: [PG.model-replacement](../shared.md#pgmodel-replacement); [SCN.replacement-breaks-dependent-content](../shared.md#scnreplacement-breaks-dependent-content)
- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation); [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Needs:
  - 外部模组呈现: [DD.compose-external-models-and-animation](req-integrate-mod-content.md#ddcompose-external-models-and-animation)
  - 骨骼姿态输入: [DD.hierarchical-bone-animation](../decisions/bone-and-controller.md#ddhierarchical-bone-animation)
  - 自定义技巧兼容: [DD.explicit-support-is-stable](req-preserve-model-semantics.md#ddexplicit-support-is-stable)
  - 动画状态输入: [DD.client-evaluates-visible-state](../decisions/animation-sampling.md#ddclient-evaluates-visible-state)
  - 高风险管线侵入: [DD.intrusive-change-needs-adjudication](../decisions/integration-risk.md#ddintrusive-change-needs-adjudication)

## DD.rendering-only-replacement

- Constraints: [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Claim: 替换仅限视觉表现；无论模型体型大小，碰撞箱、攻击距离、跳跃高度、伤害等玩法参数均遵循原版逻辑。
- Rationale: 已接受的替换兼容代价不得扩展为以外观重定义物理与战斗规则。

## DD.preserve-vanilla-attachments

- Claim: 重建主副手物品、鞘翅、披风、肩部鹦鹉等原版附着，使其按游戏状态显示并跟随骨骼姿态；同时支持创作者通过定位组隐藏原版附着并以自有几何替换外观。
- Rationale: 补回系统替换造成的附着缺失，并支持合法的自定义手持物与饰品创作。

### BC.zero-scale-locator-hides-attachment

- Claim: 定位组缩放为零时隐藏对应原版附着且不重复补画；自有替代几何不改变真实物品、装备或实体玩法状态。

## DD.preserve-game-visual-signals

- Claim: 发光轮廓、着火火焰、受击红闪、环境亮度明暗等原版视觉反馈继续作用于替换模型，不得因渲染路径变化丢失或错用状态。
- Rationale: 视觉增强不能抹除玩家判断战斗与环境所需的核心反馈。

## DD.authoring-semantics-before-optimization

- Claim: 优化与不同受支持输出路径须保持几何、姿态、UV、正反面、光照方向、透明与材质语义等价；不承诺跨环境光照、特效与 shader 差异的逐像素一致。
- Rationale: 创作者不应因内部优化或输出路径变化被迫重做作品。

### BC.named-bone-glow-is-overridable

- Claim: 骨骼名以区分大小写的 `ysmGlow` 开头时，自身几何体初始采用满额自发光（方块/天空光照均为 `15`），不向子骨骼继承；其余沿用宿主光照。动态写入发光值（`0–15`，`-1` 恢复宿主光照）持续覆盖初值且不受前缀约束，直至新建动画实例。不移除方向光、受击覆盖或 shader 处理，不承诺泛光（bloom）。

## DD.transparency-stops-at-model-boundary

- Claim: 仅保障单模型内部透明语义；跨实体与世界的透明排序遵循宿主管线，不为补齐跨对象透明改造上层管线。针对附着层与本体透明穿插，仅提供 `render layers first` 选项调节绘制先后，不保证任意交叠正确。
- Rationale: 强行接管上层透明排序越过局部替换边界，会放大对原版与其他模组的破坏风险。

## DD.bone-opacity-is-translucent-only

- Claim: 骨骼透明度仅作用于已划入透明区域的几何，不使不透明区域在运行期转为透明渐隐；创作者须适配该限制。
- Rationale: 固定透明分区边界可避免运行期动态重分区的复杂度与性能损耗。

## Uses

- [DD.local-player-controls-presentation](req-control-local-presentation.md#ddlocal-player-controls-presentation)
- [DD.default-model-is-reliability-baseline](../decisions/model-fallback.md#dddefault-model-is-reliability-baseline)
- [DD.degraded-presentation-can-recover](../decisions/model-fallback.md#dddegraded-presentation-can-recover)
- [BC.render-failure-does-not-corrupt-scene](../decisions/failure-isolation.md#bcrender-failure-does-not-corrupt-scene)
