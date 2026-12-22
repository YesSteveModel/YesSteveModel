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

- Claim: 导出物固定当次作品语义，raw 与历史作品迁移保留可唯一解释的受支持行为；开发期 Molang 仅适用下述[有界例外](#bcdevelopment-molang-semantics-use-current-contract)。
- Rationale: 分享模型须稳定复现，表示和转换不得替创作者重定义作品，缺失信息亦不靠猜测补齐。

### BC.exported-container-is-runtime-snapshot

- Claim: 除下述[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，已有容器以冻结内容定义模型行为，不受 raw 布局、后续导出规则、缓存重建或格式演进静默改写；显式再导出遵循[导出决策](../decisions/export-preprocessing.md#ddexport-runs-in-integrated-environment)。

### BC.development-molang-semantics-use-current-contract

- Claim: 开发期未发布模型的 Molang 源码重载时按现行契约求值，不冻结实验语义；来源主版本 `< 3` 的历史模型保留除以零回退与历史执行语义（迁移与再导出均保留）。此例外不放宽数据完整性及其他已支持行为的兼容承诺。

### BC.development-version-qualifiers-are-exact

- Claim: 容器、schema、缓存 ABI 或协议涉及开发版本时，仅接受完整版本严格相等；稳定版策略不得绕过，也不据此新增跨版本兼容承诺。

### BC.raw-and-legacy-formats-are-supported

- Claim: 兼容范围覆盖 raw 与 legacy v1–v3，转换后须保留受支持的几何、动画、脚本、纹理与声音语义。转换期间来源稳定由调用方和用户负责，但发现的 I/O、格式与校验错误仍须拒绝。

### BC.ambiguous-input-fails-locally

- Claim: 损坏、截断或无法唯一解释的输入必须局部拒绝、不做猜测修复，也不升级为启动失败。历史从未生效且不进入当前语义的无效内容可静默省略；未来新能力须显式引入，不得让旧制品升级后自动获得新行为。

## DD.explicit-support-is-stable

- Claim: 按明确支持、未明确维护但未禁止、禁止或不推荐三级划分兼容责任；除上述[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，明确支持的行为无条件维护。
- Rationale: 明确支持是创作者依赖的作品基线；为全部偶然效果承诺无条件兼容成本过高，广泛艺术技巧尽力维护，已劝阻特性不强迫长期维护。

### BC.compatibility-tiers

- Claim:
  - **明确支持**：除[开发期 Molang 例外](#bcdevelopment-molang-semantics-use-current-contract)外，更新不得破坏已明确支持的可观察行为（格式或协议处于 unstable 阶段亦不降级）。
  - **未明确支持但未禁止**：含广泛艺术技巧，按 best-effort 维护；仅在典型技巧正式升格为明确支持后才进入无破坏承诺，且不推广至整类。
  - **禁止或不推荐**：可在任意更新后失效，不承诺恢复。
