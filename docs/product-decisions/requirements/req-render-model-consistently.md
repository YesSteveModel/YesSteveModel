# REQ.render-model-consistently

- Claim: 替换模型须按受支持的几何、纹理与动画语义呈现，并保留理解游戏状态所需的原版视觉内容。
- Decision-status: Complete
- Motivation: [PG.model-replacement](../shared.md#pgmodel-replacement); [SCN.replacement-breaks-dependent-content](../shared.md#scnreplacement-breaks-dependent-content)
- Constraints: [CON.normal-use-isolation](../shared.md#connormal-use-isolation); [CON.visual-only-scope](../shared.md#convisual-only-scope)
- Needs:
  - 外部与姿态输入: [组合呈现](req-integrate-mod-content.md#ddcompose-external-models-and-animation); [骨骼姿态](../decisions/bone-and-controller.md#ddhierarchical-bone-animation); [可见状态](../decisions/animation-sampling.md#ddclient-evaluates-visible-state)
  - 兼容与侵入边界: [显式支持](req-preserve-model-semantics.md#ddexplicit-support-is-stable); [侵入裁决](../decisions/integration-risk.md#ddintrusive-change-needs-adjudication)

## DD.rendering-only-replacement

- Claim: 替换仅限视觉表现；无论体型大小，碰撞箱、攻击距离、跳跃高度、伤害等玩法参数均遵循原版。
- Rationale: 视觉替换的兼容代价不扩展为改写玩法规则。

## DD.preserve-vanilla-attachments

- Claim: 重建主副手物品、鞘翅、披风、肩部鹦鹉等原版附着并跟随骨骼姿态；定位组缩放为零时隐藏对应原版附着且不重复补画，允许自有几何替换外观，不改变真实物品或实体状态。
- Rationale: 补回附着缺失，并支持视觉边界内的自定义附着。

## DD.preserve-game-visual-signals

- Claim: 发光轮廓、着火火焰、受击红闪与环境明暗等原版反馈继续作用于替换模型，不丢失或错用状态。
- Rationale: 保留判断战斗与场景的核心视觉反馈。

## DD.authoring-semantics-before-optimization

- Claim: 优化与不同输出路径须保持受支持的几何、姿态、UV、正反面、光照方向、透明与材质语义等价（含已接纳艺术技巧例外）；不承诺跨环境光照、特效与 shader 逐像素一致。
- Rationale: 创作者不应因优化或路径变化重做作品。

## DD.transparency-stops-at-model-boundary

- Claim: 仅保障单模型内部透明语义，跨实体与世界透明排序遵循宿主管线；附着层与本体透明穿插仅提供 `render layers first` 调节先后，不保证任意交叠正确。
- Rationale: 接管上层排序越过局部替换边界，会放大对原版与其他模组的破坏风险。

## DD.bone-opacity-is-translucent-only

- Claim: 骨骼透明度仅作用于透明区域几何，不使不透明区域运行期渐隐；创作者须适配该限制。
- Rationale: 固定透明分区边界可避免运行期动态重分区的复杂度与开销。

## Uses

- [本地呈现控制](req-control-local-presentation.md#ddlocal-player-controls-presentation); [默认模型兜底](../decisions/model-fallback.md#dddefault-model-is-reliability-baseline); [降级恢复](../decisions/model-fallback.md#dddegraded-presentation-can-recover); [渲染隔离](../decisions/failure-isolation.md#bcrender-failure-does-not-corrupt-scene)
