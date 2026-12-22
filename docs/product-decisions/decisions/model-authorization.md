# model-authorization

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: 选择与资产权限、`RESTRICTED_AUTH`、管理例外、请求时授权
- Needs:
  - 区分作品许可: [DD.mod-and-model-licenses-are-independent](../requirements/req-understand-content-rights.md#ddmod-and-model-licenses-are-independent)
  - 本地屏蔽: [DD.local-player-controls-presentation](../requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 输入校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)
  - 受限降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)

## DD.server-decides-model-operations

- Constraints: [CON.client-input-untrusted](../shared.md#conclient-input-untrusted)
- Claim: 服务端独立裁定权威模型选择与轮盘动画并尽力通知。
- Rationale: 状态影响他人画面，客户端意图须经服务端校验。

### BC.selection-and-wheel-are-authorized

- Claim: 服务端按当前目录与授权裁定选择及轮盘；浏览或取得资产不授予选择权，客户端不得伪造他人状态。切模开关仅限主动切换普通模型，豁免 intrinsic `default`、管理指派与[目录恢复](model-identity.md#bcmodel-id-routes-domain-identity)；被拒、撤权或无合法替代时回退至 intrinsic `default`。

## DD.selection-permission-is-separate-from-asset-access

- Claim: 无权选择某模型的玩家默认仍可取得其资产以呈现他人；启用 `RESTRICTED_AUTH` 后仅可获取展示信息并接受降级。
- Rationale: 观察他人模型无需选用权；服主可按需收紧访问并承担视觉降级。

### BC.restricted-model-list-owns-access-policy

- Claim: 受限模型配置是普通模型区分 `public` 与 `auth` 的唯一依据，来源目录不隐式授权；校验失败保留上次有效策略，不放宽为全公开。管理强制指派 `auth` 模型须先授普通选择权，无绕过开关。

### BC.restricted-auth-limits-assets-and-degrades-presentation

- Claim: 目录清单、多语言文本、预览图与图标属展示信息，不授予运行资产或选择权。服务端按下表裁决选择与运行资产（几何、动画、控制器、纹理、音频、脚本）权限：

| 选择权限 | `RESTRICTED_AUTH` | 自行选择 | 展示信息 | 运行资产 |
|---|---|---|---|---|
| 有权 | 开或关 | 允许 | 允许 | 按需允许 |
| 无权 | 关（默认） | 拒绝 | 允许 | 按需允许（呈现他人） |
| 无权 | 开 | 拒绝 | 允许 | 拒绝 |

受限致远端资产不可用时，人形降级 `default`，投射物与载具恢复宿主渲染，不改写服务端选择；本地缓存与同源激活同受约束。Level 2 管理员显式 `gen-preview` 例外仅限主 `player` 目标必要依赖，不授予普通访问或选择权。

## DD.request-time-authorization

- Claim: 内容传输与管理内容请求均在服务端接纳时确定授权，先前命令或清单不代替后续检查。
- Rationale: 中途撤权会导致半份结果，新权限作用于后续请求可保持清晰边界。

### BC.accepted-transfer-keeps-admission-result

- Claim: 权限或 `RESTRICTED_AUTH` 变化仅影响后续请求；已接纳传输保留原授权，不因后续撤权中途取消。
