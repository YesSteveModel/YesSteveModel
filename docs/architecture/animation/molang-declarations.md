# 共同 Molang 声明契约

本页定义内建与公共 API（`api.annotation`、`api.molang`）的扩展签名、调用归属、组件生命周期与公共值规则。AOT 解析见[静态语言](molang-static-language.md#调用解析与局部恢复)，GUI 筛选见[解释语义](molang-interpreter.md#冻结-java-调用)，类级冻结见[扩展接入](../integration/overview.md#扩展接纳与声明发布)。

## 作者签名

- **注解与命名**：公共扩展用 `@YsmEntityComponent`/`@MolangFunction`（默认 `alwaysOrigin = false`、`effect = CONTEXT`）；内建用 `@BuiltinComponent`/`@BuiltinFunction`（默认 `effect = STABLE`）。公共扩展禁用保留前缀 `ysm`/`math`/`query`/`ctrl`/`tlm`/`fn`/`v`/`c`/`t`。单类可导出多 namespace 且每 owner 仅一实例，不同类共 namespace 仍隔离组件状态。
- **类与构造器**：成员声明须来自 `EntityComponent<E>`，泛型替换后 view 的 `E` 须与组件 `E` 精确相等；需实例化时须提供 `public Foo(AnimatableEntity<E> owner)`。

| 形状 | 可选 view 后的 Java 参数 | 脚本 arity（`F` 固定，`D` 尾默认） |
|---|---|---|
| `FIXED` | 固定参数 | `min = max = F` |
| `OPTIONAL` | `int argc` + 固定 + 连续尾默认 | `min = F - D`, `max = F` |
| `VARIADIC` | `int argc` + 固定前缀 + 尾数组 | 省略 `min` 取 `F`；`min >= F`、`max >= min` |

`argc` 计脚本实参个数（不含 view、`argc` 与默认补齐），VARIADIC 禁混默认参数，载体仅限 `boolean`/`int`/`float`/`String`（显式 `UNSET` 计入 `argc`）。同类同名重载组共享 scope/subject/静态性/effect/返回与可空标记（`int`/`float` 冲突或跨类同名整类拒收）；AOT 与解释共用排序：精确匹配优于标量转换 → 逐参支配 → 规范 JVM 签名最小。

## 调用归属

- `SUBJECT`（`alwaysOrigin = false`）：仅静态方法，按当前目标 subject 判资格并注入目标环境（采样读完成样本，远端玩法读投影）。
- `ORIGIN`（`alwaysOrigin = true`）：静态与成员方法，按源实体判资格并用源 receiver/上下文。
- **三态 effect**：`STABLE` 允 AOT 同主体直线段复用；`CONTEXT` 随调用推进；`ACTION` 有副作用（三者均计入 registry、`BindingPlan` 与 ABI 身份）。
- **执行序**：固定 ACTION 权限 → scope subject 资格 → 左到右求参 → 调用方法；门禁拒收即返缺值/no-op，不求参、不调 provider。
- **`ysm.require_reset()`**：零参 void `ORIGIN` `ACTION`（箭头目标不可替远端申请）；仅本机世界本体 MAIN 会话记单次标记（兼容重绑沿用、完整替换丢弃，不自行开页/发包，见[轮盘重置](../client-presentation/overview.md#轮盘重置)）。

## 世界特效内建

下列 `ysm.*` 均为 `ORIGIN`（箭头不转移实例/骨骼/镜头资格），可选尾参逐一省略。

| 声明 | 许可与返回 | 语义边界 |
|---|---|---|
| `fx_pulse(name, duration [, a..d])` | ACTION，void | 向当前世界主体同名定义排队，载荷按值捕获（缺省/非有限归零） |
| `fx_age()` / `fx_duration()` / `fx_progress()` / `fx_arg(i)` | CONTEXT，float | 仅在[实例参数求值](molang-runtime.md#调用许可与预算)及嵌套调用内有效，外侧/越界返零；条件实例仅年龄有效 |
| `bone_bloom(name, intensity [, r, g, b])` | ACTION，void | 线性染色缺省白、允许 HDR，强度 0 显式关纹理发光 |
| `bone_distortion(name, strength)` | ACTION，void | 折射倍率初值 1，0 关闭 |
| `camera_fx(ch, intensity [, r..b])` / `camera_pulse(ch, dur, intensity [, r..b])` | ACTION，void | 仅本机世界玩家；强度 0 清持续值或忽略脉冲，tint 钳至 [0, 1] |

未知骨名、负值或非有限值弃整次骨写入，最后有效写入跨轮保持至重写或撤销；镜头每通道以持续强度与 `(1 - progress)²` 衰减脉冲竞争（等强取后写者整组参数，最后应用上限，落选脉冲照常计时）。

## 公共业务 view

注入首参须精确为 `MolangContextView<E extends Entity>`（无 view 静态方法默认 `Entity`），仅暴露 `subject()`、只读 `subjectSample()` 与 origin `inputs()`。同轮复用载体直传 provider；**同步借用前提**：仅当次同步调用内只读借用，不缓存、不跨线程、不重入执行入口、不强转内部实现，逃逸须复制载荷。

## 数学 intrinsic

`MathDeclarations` 将 14 个脚本数学名映射至引擎闭集运算（无 provider、不走门禁；随机属普通声明，`math.pi` 为常量）。AOT 消费有限标量返回有限 F32，GUI 允原语处理 IEEE 中间值并于消费点检查。

## 组件生命周期

| hook | 调用契约 |
|---|---|
| `setRenderTarget(target)` | 首次绑定与 target 变更时更新关联（候选期用显式 `target`）；不清历史/不关 target |
| `tick(prev, cur)` | 首次零跨度；仅 owner 接纳新实体 tick 时调一次，跳 tick 不补 |
| `update(prev, cur, pt)` | 首次零跨度；主动画时间前进时调用（tick），限频恢复一次消费累计跨度 |
| `beginEval(event)` | 每次完整求值（含 observation）前借用 event，不推进历史 |
| `endEval()` | 对每个成功 `beginEval` 组件恰好调用一次，清临时借用、不提交效果 |

单实体串行窗口同步调用；`beginEval` 自抛异常自清，holder 对成功前缀逆序 `endEval`；失败按安装隔离，不撤类全局资格。

## 值与 presence

| Java 返回 | 值规则 |
|---|---|
| `boolean` / `int` | 必有值 BOOL / F32（含 `false`/零） |
| `float` / `Float` | 默认有限有值（保 ±0）；`@MolangNullable float` 与 `Float` 的非有限/`null` 为类型化 missing |
| `Boolean` / `Integer` / `String` | 装箱 `null` 为类型化 missing；`String` `null` 归一空串 |
| 精确平面 record `R` / `Entity` | 默认 non-null；仅专用 `@MolangNullable` 允 `null` 作同 schema missing |
| `List<Entity/String/R>` / `FloatList` | 只读不可变数组，容器/元素/字段均不可 `null` |

平面 record 须 `public` 非泛型，字段仅限 `boolean`/`int`/`float`/非空 `String`（拒嵌套/数组/装箱 `List`/`long`/`double`/`Optional*`）。空列表/空串/全零 record/零向量属有值；missing 消费为 Java `boolean`/`int`/`float`/`String` 传 `false`/`0`/`+0`/`""`。生产代码信任 non-null/有限/不可变承诺（不调作者 `equals`/`toString`）；返回值视作不可变 Foreign，写隔离见[静态语言](molang-static-language.md#对象隔离与字段写)与[解释语义](molang-interpreter.md#平面结构体与字段写)。

## 门禁默认表

门禁拒收时不求参、不产诊断：`void` 为 no-op，原始/装箱标量返同类型 BOOL/F32 missing，`String`/record/vector/只读数组/`Entity` 返同 schema missing。声音接口经 `int`/`String` 重载分命名空间（`0` 匿名，`"0"` 字符串空间）；`float` 转 `int` 按 Java narrowing。

## 实现与验证入口

| 核心类 / 包 | 职责 |
|---|---|
| `api.annotation` / `expression.annotation` | 公共与内建声明注解（含专用 `@MolangNullable`） |
| `UnifiedDeclarationProcessor` | 编译期注解处理与签名/构造器/元数据生成 |
| `DeclarationCollector` / `DeclarationSchema` | 类级资格、冲突、all-of 依赖核验与 registry 冻结 |
| `MathDeclarations` | 14 个闭集数学 intrinsic 映射 |
| `MolangContextView` / `EntityComponent` / `DeclarationComponentScope` | 受限视图、组件生命周期与逆序 `endEval` 作用域 |

验证：[provider 契约审计](../../verification/molang-declarations.md#provider-契约审计) · [动画问题](../../status/known-issues/animation.md)。
