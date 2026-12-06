# Molang 静态语言规则

本页定义 AOT 编译路径下的静态定型、调用恢复、presence 传播与对象写入语义。GUI 动态差异见[解释语义](molang-interpreter.md)，扩展契约见[共同声明](molang-declarations.md)。

## 对象 presence

对象含 `String`、平面 record（含 vector）、只读数组与精确 `Entity` 引用；空串、空数组、全零 record 与零向量均属有值。标量消费在编译期定型转换，来源只求值一次、不改源状态：

| 合法来源 | F32 消费 | BOOL 消费 |
|---|---|---|
| 有限 F32 `x` | 保留原 bit 位（含 ±0） | `x != 0` |
| BOOL `false` / `true` | `+0` / `1` | 原值 |
| 普通 `unset`、`null`、类型化 missing | `+0` | `false` |
| 空 `String`、零长度只读数组 | `+0` | `false` |
| 非空 `String`、非空只读数组、其余非缺值对象 | `1` | `true` |

`String` 不解析数字（`"0"`/`"false"`/空白皆得 `1`/`true`）。

- **相等比较**：F32/BOOL 按数值；对象与标量比较先将对象投影为 F32、标量保原值；同型 `String`/record/数组按内容，`Entity` 按身份 `==`（异型对象禁比，不调作者 `equals`/`toString`）；已定型 F32/BOOL/`String` 含缺值时 missing 按 `0`/`false`/`""` 参与且彼此相等。
- **`??` 与 presence 传播**：`??` 仅查缺值（`0`/`false`/空串/空数组留左侧）。缺值观察从 `??` 左侧沿复制/赋值/分支/函数反向传播：被覆盖变量跟踪已/未初始化，余者归一默认值；`Roaming` 必有值（`+0`），直接读与已证路径不求 `??` 右侧；临时 watch 沿冻结表示不反向开跟踪。
- **字面量清空**：向已定型对象目标写原始 F32 零或 BOOL `false` 字面量触发同 schema 清空，不跨类型互转。

## Literal 边界与定型

- **字面量与弱零**：`null` 编为 `unset`；字面量资格取折叠前原始节点（`(0)` 是，`+0`/`-0`/`1-1` 非；非有限字面量拒收）。F32 零字面量写未定型位仅作弱依据（同流有对象依据则解为对象缺值，仅剩弱零则定为有值 `0` F32）；BOOL `false` 直接定 BOOL，仅目标已定对象时作清空。
- **合流、统一与特化**：未声明槽/分支/同版函数返回仅允 F32 与 BOOL 异型合流为 F32；持久槽跨全 target 统一。用户函数按调用点静态实参类型、供参形状与消费需求派生有限特化版；递归组入口固定签名、回边须匹配（多态递归为静态错）。局部恢复后基于有效树重建版本、槽布局与 effect。

## 运算符分组

优先级高到低：调用/成员/索引 → `->` → `!`/`-`/`+` → 乘除 → 加减 → 大小比较 → 相等比较 → `&&` → `||` → `?:` → `??` → `=` → `return`（`=` 与 `?:` 右结合，余二元左结合；`ref->q.x + q.y` 等价 `(ref->q.x) + q.y`，`a->b->q.x` 等价 `(a->b)->q.x`）。

## 引用与箭头

- **`Entity` 引用**：保持对象身份，`null` 表 missing；可经 `v.*`/`t.*`/条件/函数/只读 `Entity` 列表与冻结 transient 传递（不支持成员/Roaming/持久化）。
- **箭头 `lhs -> rhs`**：parent 环境求 LHS 一次（限 `Entity`/`unset`）；`null`/已移除/跨世界时跳 RHS 返对应 missing；合法时捕获目标最近完成样本，不要求目标装模型、不取执行权。目标移除不自动清源槽（对引用用 `??` 仅查 `null`，对解引用用 `??` 才在目标失效时回退）。RHS 词法控制流沿原边界传播，函数、变量槽、ACTION 许可、深度与诊断留在源实体。

## 循环与函数深度

`LOOP` 求 F32 次数一次，迭代 `min(Math.round(count), 1024)` 次（非正零次）；`FOR_EACH` 遍历全元素。活跃用户函数深度默认上限 32，第 33 层求参前拒，仅成功进入者 `finally` 递减；箭头与拆分 helper 共源帧，超限仅截断当前表达式。

## 来源版本与除法

算术 `NaN` 静默归有值 `+0`，±Infinity 于消费边界失败（AOT/GUI/临时一致）。接收模型 `origin_ver` 主版本 `< 3` 时除以 ±0 回退有值 `+0`，否则关闭（`main`/`arm`/GUI/默认补全/公共函数沿接收模型，临时沿所借安装；左右操作数各求一次，不影响 `%`/数学/provider 内除法），见[模型兼容](../asset-pipeline/model-compatibility.md)。

## 调用解析与局部恢复

### 来源源码与语法恢复

转换器在同级分号、块尾或独立段尾同步，坏语句替为 `UNSET` 并告警。指令字段主版本 `< 3` 按历史注释严格解析（首错整项替 `0`）；其余跨项解析完整块并在缺闭合时自下段恢复；临时 `watch`/`execute` 严格解析。见[资产管线总览](../asset-pipeline/overview.md)。

### 静态调用解析

- **局部恢复与无括号调用**：缺符号或 callable 参数数不符仅该调用替 `UNSET` 并跳实参；实参不可转/无重载/误形态按静态错降级整句。解析为外部 Java 函数时 `f` 与 `f()` 皆零参调用（不可作左值）。
- **`STABLE` 复用**：单次顶层求值同主体直线段内，AOT 对同 `STABLE` 重载（含无参裸读与显式零参）复用首调结果（含类型化缺值）；分支/汇合/短路/循环/主体切换/`CONTEXT`/`ACTION` 或非 `STABLE` 调用终止区间。
- **重载、返回与数学降级**：按[作者签名](molang-declarations.md#作者签名)选重载；`@MolangNullable float`/`Float` 在返回边界将非有限/`null` 归 missing；源码数学降级为闭集 intrinsic。

## 对象隔离与字段写

Java 返回 record 与只读数组不可变；可写 record 字段写三步隔离：**捕获槽位与接收者 → 求右侧并转换 → 检缺值、复制平面 record 并发布**（右侧别名见旧值、重写该槽不改接收者、中途失败不发半写入）。临时 record 写省去写回，missing 字段写在右侧后失败。

## 领域边界与失败

持久 AOT 在最近块语句或程序根将静态坏语句降级 `UNSET`（坏赋值右侧不执行，同级语句继续）。语言规则、声明事实与兼容摘要构成预期 artifact 身份，实现变化触发重编，见[Molang 运行设计](molang-runtime.md#共享产物准备与准入)。

## 实现与验证入口

| 核心类 | 职责 |
|---|---|
| `WholeUnitSemanticCompiler` / `StaticValuePlan` | 全 target 静态定型、presence 传播与函数特化 |
| `ExpressionHost` / `ExpressionPolicy` | 语言选项（含 `origin_ver` 除零）、深度策略与摘要冻结 |
| `MathDeclarations` / `MolangContext` | 闭集数学映射、`Entity` 引用与 `derive` 箭头子环境 |
| `AnimationStore` / `ExpressionArtifactLookup` | artifact 身份查找与 AOT 类加载 |

验证：[Molang 声明验证](../../verification/molang-declarations.md) · [动画问题](../../status/known-issues/animation.md)。
