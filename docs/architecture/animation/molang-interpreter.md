# GUI Molang 解释语义

本页定义普通 GUI 路径下 Molang 表达式的独立准备、动态值与动态调用语义。路径选定见[执行用途与主体资格](molang-runtime.md#执行用途与主体资格)，公共投影与控制流沿用[静态语言](molang-static-language.md)，扩展契约见[共同声明](molang-declarations.md)。

## 独立准备与来源

- **按需准备与来源寻址**：GUI 打开模型仅索引函数名，骨骼程序引用由命中[GUI 插值段](controllers-and-playback.md#gui-插值段的生命周期)按原帧序绑定，实际求值才准备。共享程序按结构位置、角色与源序号登记（本地与默认补全独立）；每次只交付当前消费程序，但结构与字面量校验覆盖完整编码（含不可达分支与门禁拒收实参）。首次准备静态告警随共享程序保留。
- **语句恢复**：按求值序分析最近块直接子句或顶层根可达出口：全部可达出口为可确定脚本错误时告警一次并整句替为 `UNSET`（跳过写入与动作）；若正常结果、词法转移或更早运行故障仍可达则保留实际求值序与先行效果。
- **共享环境与函数延迟绑定**：同动画集代共享解释环境，变量与 Roaming 名登记为只追加稳定整数槽（并发仅同步名称登记）。用户函数准备期仅绑名称与来源，首次调用才读并准备函数体（仅完整有效本地与默认范围可写负缓存）。调用序：缺名/参数数不符返 `missing` → 查源帧活跃深度（第 33 层先截断）→ 获取并准备函数体 → 左到右求参并建私有局部帧执行（继承查询环境、源变量与源权限）。公共语言规则沿用[来源版本与除法](molang-static-language.md#来源版本与除法)、[运算符分组](molang-static-language.md#运算符分组)、[循环与函数深度](molang-static-language.md#循环与函数深度)与[引用与箭头](molang-static-language.md#引用与箭头)。

## 数值消费

算术沿用[来源版本与除法](molang-static-language.md#来源版本与除法)。闭集数学允许原语处理 IEEE 中间值（如 `math.mod(x, ±0) -> +0`、`math.pow(x, ±0) -> 1`、`math.abs` 可传无穷），于消费点查有限性；承诺有限的 Java 返回直接信任，可空返回按共同声明归一。

| 消费边界 | 有限性检查与失败后果 |
|---|---|
| 条件/逻辑/比较/循环次数/索引/整型转换 | 使用前检查 |
| 变量/字段/Roaming 写、函数参数与返回 | 交付前检查，失败不写、不进函数体 |
| 获准 Java 实参 | 左到右逐参检查，失败停后续求参及调用 |
| 顶层有值结果 | 交付前检查，失败结束实例；丢弃值不检 |

消费边界前已执行的获准效果保留不回滚；动态类型失配亦在实际消费点失败。

## 动态变量与缺值

变量与局部变量按稳定整数槽访问动态值数组（含值与缺值状态）；赋值/传参/返回/`??` 保留 `missing`，未初始化 `t.*` 读出未指定值（可能见复用残留），标量消费按[对象 presence](molang-static-language.md#对象-presence)供 `+0`/`false` 不回写槽。程序首次进入按需扩容实例数组；外部按名只读未知名称返 `missing` 不登槽。Roaming 经 `newRoamingState(role)` 创建，环境仅共享名称-槽位目录，值/成员集/dirty 归实例（外部 full 清零已知字段、patch 覆盖携带字段）。

## 平面结构体与字段写

GUI 用不可变平面 `Map` 保存脚本结构体，字段值限 F32、BOOL、`String` 和 `missing`。与 [AOT 的快照写入](molang-static-language.md#对象隔离与字段写)一样，先捕获槽和接收值，再求右侧，成功后才发布。右侧改槽或扩容不改变捕获值。写缺值等价于删字段，即使所有字段都缺失，结构体本身仍有值。

GUI 按写入时的接收值决定行为，无需预先确定[全目标布局](molang-static-language.md#隐式脚本结构体)。

- 缺值、F32 或 BOOL 可转为新结构体。已有脚本结构体保留其余字段。变量中的 Java record 可转为独立脚本结构体，临时 record 写省去写回。AOT 仍要求槽类型唯一，声明 record 保留声明约束。
- `String`、数组、引用接收值或非法字段值在实际写入时失败。右侧或写入失败均不发布本次更新，已发生的效果保留。

## 比较

F32、BOOL、对象标量投影、同类 `String` 和数组内容与引用身份沿用[静态语言](molang-static-language.md#对象-presence)。脚本结构体同样按[有值字段名及内容](molang-static-language.md#脚本结构体比较)比较。GUI 中异型对象不等。缺值彼此相等，与非缺值 F32、BOOL、`String` 按 `+0`、`false`、`""` 比，与结构体、数组、引用一律不等。

## 冻结 Java 调用

- **许可折叠与继承**：顶层上限为 `CONTEXT` 时，已链接 `ACTION` 调用在准备期直接折叠为声明类型 missing/void（实参不可达）；允许 `ACTION` 时执行期仍查宿主窗口与主体资格。用户函数沿调用帧继承当次顶层许可（含箭头派生），见[重复观察隔离](../../product-decisions/decisions/animation-isolation.md#ddrender-observation-does-not-repeat-actions)。
- **逐参筛选与缺值链**：无括号与空括号皆零参；运行时按 `ACTION → subject → argc` 后左到右逐参求值并按实际类型筛选候选，按[作者签名](molang-declarations.md#作者签名)选唯一方法（全失配即停并保先前效果）。门禁拒收返回的带类型列表/record 缺值，后续成员/索引沿冻结声明产出对应缺值、不调底层 getter。
- **启动链接与隔离**：服务发布前以冻结声明与 `FakePlayer` 计划链接共享只读 `ExpressionBinding`（与 AOT 独立）。箭头仅切查询环境，`ROOT` 取自源帧。

## 实例、驻留与失败

同 `AnimationStore` 实例共享程序与名称目录，独占变量/局部激活/controller/组件与 `MolangContext`（复用根外壳与根局部缓冲，退出清临时借用；递归持独立局部帧，箭头共享当前帧）。

- **故障分类**：合法缺值/证实缺名/参数数不符/门禁拒绝为正常返回；结构损坏/链接失败拒准备；运行类型错/声明方法异常/消费期准备失败结束本 GUI 实例（保先前效果，共享程序可复用）；函数深度超限截断当前表达式；严重 `Error` 沿[求值失败](molang-runtime.md#求值失败)传播。
- **取消点**：仅限活跃函数深度（不限 AST/箭头深度）；取消检查在准备入口/解码/函数读取及执行入口/循环回边/函数读取前后/顶层交回点，取消不发布。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `InterpretedExpressionPrograms` | GUI 按需准备、告警留存与用户函数缓存 |
| `InterpreterEnvironment` | 共享只追加名称-槽位目录与 Roaming 构造 |
| `ExpressionBinding` / `MethodHandle` | `FakePlayer` 冻结声明链接与动态重载分派 |
| `EntityExpressionRuntime` / `AnimationStore` | 解释出口分发、上下文复用与共享程序驻留 |

验证：[Molang 集成验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
