# REQ.preserve-model-semantics

- Claim: 模组更新和模型迁移必须持续维护已经承诺支持的模型可观察行为，使创作者不因内部演进被迫重做作品。
- Decision-status: Complete
- Motivation: [PG.creator-controlled-content](../shared.md#pgcreator-controlled-content); [PG.maintainable-open-mainline](../shared.md#pgmaintainable-open-mainline)
- Needs:
  - 迁移与导出中的署名保留: [DD.visible-creator-attribution](../decisions/selection-and-attribution.md#ddvisible-creator-attribution)
  - 迁移与导出中的许可声明: [DD.mod-and-model-licenses-are-independent](req-understand-content-rights.md#ddmod-and-model-licenses-are-independent)
  - 用户主动限制本地呈现: [DD.local-player-controls-presentation](req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 保持创作结果与输出等价: [DD.authoring-semantics-before-optimization](req-render-model-consistently.md#ddauthoring-semantics-before-optimization)
  - 显式生成新制品: [DD.export-runs-in-integrated-environment](../decisions/export-preprocessing.md#ddexport-runs-in-integrated-environment)
  - 定位组隐藏兼容: [DD.locator-hiding-is-supported-customization](req-render-model-consistently.md#ddpreserve-vanilla-attachments)
  - 默认动画兼容: [BC.default-animation-interface-is-stable](../decisions/bone-and-controller.md#bcanimation-reuse-does-not-guarantee-artistic-fit)

## DD.semantic-freeze-at-export

- Claim: 导出物会固定当次作品语义，raw 与历史作品迁移则保留所有可唯一解释的受支持行为。开发期 Molang 仅适用下述[有界例外](#bcdevelopment-molang-semantics-use-current-contract)。
- Rationale: 分享出的模型需要稳定复现，存储表示和转换方式不能替创作者重定义作品，缺失信息也不能靠猜测补齐。

### BC.exported-container-is-runtime-snapshot

- Claim: 除下述[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，已有容器以冻结后的内容定义模型行为。Raw 布局、后续导出规则、缓存重建或内部格式演进均不得静默改写这一行为。显式生成新制品遵循[完整导出契约](../decisions/export-preprocessing.md#bcexport-produces-complete-independent-artifacts)。

### BC.development-molang-semantics-use-current-contract

- Claim: 当前未发布开发期模型的 Molang 源码在重新准备或加载时采用现行契约，不承诺对开发期实验语义做历史冻结。来源主版本 `< 3` 的模型仍保留历史除以零回退与历史执行单元语义（迁移与再导出均保留来源行为版本）；主版本 `≥ 3`、版本缺失或非法时关闭除以零回退。此例外仅覆盖上述开发期 Molang 演进，不放宽模型数据完整性及其他已支持行为的兼容承诺。具体语言范围、动态/静态执行划分与错误恢复规则由下游架构文档维护。

### BC.development-version-qualifiers-are-exact

- Claim: 当容器、schema、缓存 ABI 或协议涉及开发版本时，只接受完整版本严格相等的组合；稳定版策略不能绕过该门禁，也不据此新增跨版本兼容承诺。具体版本门禁规则由下游维护文档定义。

### BC.raw-and-legacy-formats-are-supported

- Claim: 当前兼容承诺覆盖 raw 以及 legacy v1、v2、v3，不得因输入格式较旧而将已有受支持作品排除在兼容范围之外。历史模型转换为当前制品后，原有的受支持几何、动画、脚本、纹理及声音语义仍须保留，容器组织形式或编码演进不构成丢失行为的理由。

Raw 与历史来源导入以转换期间来源保持稳定为前提，由调用方和用户负责；转换期间发生外部并发修改时不保证结果，但导入器仍须拒绝实际发现的 I/O、格式与校验错误。

### BC.ambiguous-input-fails-locally

- Claim: 损坏、截断或无法唯一解释的输入必须明确拒绝对应内容，不做猜测性修复，也不得让普通模型迁移失败升级为游戏启动失败。Raw 中无法识别的模型音频仅产生非致命警告并省略该音频，而已识别为受支持格式但内容损坏时必须拒绝转换。

历史输入中已经明确不生效、从未产生可观察效果且不进入当前语义的无效内容（含旧消费方始终无法解释的无效媒体字节）可直接静默省略；未来新增能力必须显式引入，不得让旧制品在运行时升级后自动获得此前不存在的行为。

## DD.explicit-support-is-stable

- Claim: 兼容责任按三个级别划分：明确支持、未明确维护但未禁止、禁止或不推荐。除上述[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，明确支持的可观察行为无条件维护。
- Rationale: 明确支持的能力是创作者可以依赖的作品基础，而为全部偶然效果承诺无条件兼容会无限放大维护成本；广泛使用的艺术技巧值得尽力保留，已劝阻的行为则不强迫主线长期维护。

### BC.compatibility-tiers

- Claim:
  - **明确支持**：除上述[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，模组更新不得打破已明确支持的可观察模型行为；表示调整、性能优化与技术栈变化均不构成破坏理由（格式与协议处于 unstable 阶段亦不降低此承诺）。
  - **未明确支持但未禁止（含借助实现特性形成的广泛艺术技巧）**：按尽力维护（best-effort）处理；仅当某项典型技巧被正式提升至明确支持范围后，才进入无破坏性变更承诺，且不自动推广至整类技巧。
  - **禁止或不推荐**：可能在任意更新后失效，不能据此要求恢复。

默认动画复用的尽力维护边界见 [BC.default-animation-interface-is-stable](../decisions/bone-and-controller.md#bcanimation-reuse-does-not-guarantee-artistic-fit)，定位组隐藏的显式承诺按 Needs 中指向的条目查阅。

## Uses

- [DD.local-player-controls-presentation — 主动控制不改写作品语义](req-control-local-presentation.md#ddlocal-player-controls-presentation)
- [DD.visible-creator-attribution — 模组处理范围内的署名保护](../decisions/selection-and-attribution.md#ddvisible-creator-attribution)
