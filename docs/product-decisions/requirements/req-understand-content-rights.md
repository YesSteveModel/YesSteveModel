# REQ.understand-content-rights

- Claim: 玩家、创作者和分发者能够区分模组与模型的权利和许可，并获知制作组对模型内容、交易及保密性的责任边界。
- Decision-status: Complete
- Motivation: [PG.creator-controlled-content](../shared.md#pgcreator-controlled-content); [PG.maintainable-open-mainline](../shared.md#pgmaintainable-open-mainline)
- Needs:
  - 展示来源创作者: [DD.visible-creator-attribution](../decisions/selection-and-attribution.md#ddvisible-creator-attribution)
  - 区分联机操作权限: [DD.selection-permission-is-separate-from-asset-access](../decisions/model-authorization.md#ddselection-permission-is-separate-from-asset-access)

## DD.mod-and-model-licenses-are-independent

- Claim: 模组与模型分别适用自身的权利归属和许可证；双方不因加载、导出、展示或分发而自动改变彼此的许可。
- Rationale: 开源模组提供工具，模型来自各自拥有授权条件的独立创作者；绑定二者许可会误导使用、修改与分发判断。缺少许可证类型时默认保留所有权利，避免将未声明误解为开放授权；许可展示仅复用清单声明，不引入制作组逐件审查或担保责任。

### BC.model-use-does-not-relicense-either-work

- Claim: 模组的开源许可不自动授予模型的使用、修改或再分发权，模型许可证也不反向修改模组的开源许可。该独立性不免除实际复制或改编代码、内置模型及第三方素材时原有的许可义务。

### BC.model-license-declaration-travels-with-model

- Claim: 模型清单中的许可声明应在导出、分享及模型信息展示中保留，不得套用模组许可。未显式指定许可证类型（或元数据缺省）时，默认按 `All rights reserved`（保留所有权利）解释和展示，不得覆盖已有显式声明。展示或默认值均不构成制作组对权属或授权有效性的认证与担保。

### BC.runtime-permission-is-not-copyright-permission

- Claim: 服务端允许选择或取得模型、模型可被技术读取，以及模型声明免费使用，均不替代作品许可证及权利人授权；模型许可声明也不自行授予服务端控制的选择或资产访问权限。

## DD.disclose-content-responsibility-boundaries

- Claim: 向使用者提供可阅读的免责声明，明确模组免费、模型保密风险、第三方模型交易与内容责任，以及制作组的内容立场。
- Rationale: 玩家需形成合理预期，不能将技术能力当作保密保证、交易担保或制作组背书；同时免责声明不得削弱模组对正常游戏可用性的既有承诺。

### BC.disclaimer-states-service-and-content-boundaries

- Claim: 免责声明必须涵盖下表边界（文字可调整，但不得扩大为对所有情形免责）；内容立场与责任告知本身不承诺模型内容自动识别、逐件审核或交易纠纷裁决。

| 主题 | 必须告知的边界 |
|---|---|
| 模组费用与质量 | 模组本体免费下载与使用，致力于安全稳定体验；这不表示第三方模型必须免费。 |
| 模型保密性 | 制作组不保证模型保密性；容器、访问限制等能力不构成防提取、防复制或防泄露承诺。 |
| 模型交易 | 制作组不参与第三方模型交易，不提供履约或交易担保，纠纷由参与方自行处理。 |
| 权利与内容责任 | 模型权利归相应权利人，创作者及发布者对内容与授权合法性负责；用户内容不代表制作组立场或认可。 |
| 内容立场 | 不得制作违法模型；制作组反对 NSFW 或 R18 内容创作，且不参与此类创作。 |
