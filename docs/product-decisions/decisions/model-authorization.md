# model-authorization

- Requirement: [REQ.bounded-model-distribution](../requirements/req-bounded-model-distribution.md#reqbounded-model-distribution)
- Select: auth 分类、选择与资产及展示权限、`RESTRICTED_AUTH`、管理例外、请求时授权
- Needs:
  - 区分作品许可与联机权限: [DD.mod-and-model-licenses-are-independent](../requirements/req-understand-content-rights.md#ddmod-and-model-licenses-are-independent)
  - 客户端主动屏蔽: [DD.local-player-controls-presentation](../requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)
  - 客户端校验: [DD.validate-client-before-effect](trust-boundaries.md#ddvalidate-client-before-effect)
  - 受限降级: [DD.default-model-is-reliability-baseline](model-fallback.md#dddefault-model-is-reliability-baseline)

## DD.server-decides-model-operations

- Constraints: [CON.client-input-untrusted](../shared.md#conclient-input-untrusted)
- Claim: 服务端独立裁定玩家的权威模型选择并尽力通知观察者与本人；轮盘动画属于当前选择的表现增量。
- Rationale: 模型选择与轮盘状态会影响其他玩家画面，客户端意图必须统一经服务端校验。

### BC.selection-and-wheel-are-authorized

- Claim: 服务端按当前目录与 grant 裁定选择资格；浏览列表或取得资产不授予选择权。切模开关约束玩家主动切换普通模型（含普通 builtin）及纹理，豁免 intrinsic `default`、管理指派与服务端按[目录恢复规则](model-identity.md#bcmodel-id-routes-domain-identity)的恢复（恢复仍受目录与 grant 约束，缺失旧纹理时回退默认纹理）。主动选择被拒、被撤权或无合法替代时，服务端回退至 intrinsic `default` 并通知观察者与本人。

## DD.selection-permission-is-separate-from-asset-access

- Claim: 无权选择某模型的玩家默认仍可取得其资产以呈现他人；启用 `RESTRICTED_AUTH` 后，无权玩家仅可获取展示信息并接受呈现降级。Level 2 管理员显式 `gen-preview` 可独立取得主目标必要依赖，不要求持有选择 grant。
- Rationale: 观察他人模型是联机共享呈现的基本需要，不应要求观察者具备选用权；服主可按需收紧访问并承担相应视觉降级。

### BC.restricted-model-list-owns-access-policy

- Claim: `RESTRICTED_MODEL_LIST` 是普通用户模型区分 `public` 与 `auth` 的唯一依据（默认空；builtin 独立可用，intrinsic 不参与分类），按 `path:` 或 `id:` 区分大小写匹配。来源目录不授权，分类不增删玩家 grant；旧版模型 auth 指令与重载默认 auth 参数不再提供。
- Claim: 配置重载后对完整目录重新分类；校验失败时报错并保留上次有效策略，绝不视为空列表或覆写磁盘配置（启动无有效配置则仅发布 builtin）。模型由 `public` 转为 `auth` 时，无 grant 的当前选择按撤权处理，已接纳传输不受影响。管理强制指派 `auth` 模型前须先显式授予普通 grant，不提供 `ignore_auth` 绕过。

### BC.presentation-access-does-not-grant-model-content

- Claim: 目录清单、多语言文本、预览图与图标属于展示信息；即使启用 `RESTRICTED_AUTH` 且无选择权仍可获取，但不授予运行资产权或选择权。

### BC.restricted-auth-limits-assets-and-degrades-presentation

- Claim: 服务端按下表判定选择权与运行资产（几何、动画、控制器、纹理、音频、脚本）访问权：

| 选择权限 | `RESTRICTED_AUTH` | 自行选择 | 展示信息 | 运行资产 |
|---|---|---|---|---|
| 有权 | 开或关 | 允许 | 允许 | 按需允许 |
| 无权 | 关（默认） | 拒绝 | 允许 | 按需允许（用于呈现他人） |
| 无权 | 开 | 拒绝 | 允许 | 拒绝 |

受限导致远端玩家资产不可用时，人形降级到 `default`，投射物与载具恢复宿主渲染，不改写服务端选择。本地缓存或同源激活同样受当前策略约束。管理员 `gen-preview` 例外仅限主 `player` 目标必要依赖，不授予普通访问或选择权。

## DD.request-time-authorization

- Claim: 每次内容传输及独立管理查询、主目标获取和上传请求，均在服务端接纳时授权；先前命令或清单不能代替后续检查。
- Rationale: 已接纳传输代表生效授权，中途撤权会导致残缺结果；新权限作用于后续请求可保持清晰边界。

### BC.accepted-transfer-keeps-admission-result

- Claim: 权限或配置变化仅作用于后续请求；已接纳传输保留原授权结果，不因后续撤权中途取消。涉及持久写入的请求须绑定同一会话与当前目录精确成员，已结束请求不得重放生效。
