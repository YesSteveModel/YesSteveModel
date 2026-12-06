# Molang 指令历史容器

这五份 v3 容器由旧版 v3 writer（`ysm-native` 提交 `99159f789814b031728d0d643745aede7293360e`）生成，覆盖实存字符串序列穿过 native、JNI、转换与宿主入口的情况。文件名中的 `v31`、`v32` 表示外层容器格式，`origin32`、`origin33` 表示 manifest 中的来源级别（分别映射到 `2.7.0`、`3.0.0`）。同一份容器中的 `timeline`、`on_entry` 和 `on_exit` 输入相同。

| 场景 | 断言 |
|---|---|
| `boundary` | 单项中的跨行减法和分成两项的赋值加独立语句产生不同结果。 |
| `returning` | 每项独立执行时，首项的 `return` 不会跳过第二项。 |
| `bad` | 坏赋值生成一处定位告警。历史模式用常量 `0` 替换整项，现代模式保留两侧写入。 |
| `round_trip` | 项序、UTF-8、空字符串与重复项经历完整导入并保留相应效果。 |
| `empty` | 空数组生成零执行单元。 |
| `quoted_note`、`quoted_write` | 含内部引号的独立注释不产生告警。注释之间的赋值仍执行。 |

`v32` 样本均存有 `merge_multiline_expr = true`，`v31` 不存此开关。分段结果来自容器内的实存项。`InstructionSourceIntegrationTest` 通过真实 JNI 读取这些字节并重开暂存成品，同时用生成的 raw、v1、v2 输入验证转换时才应用的合并开关。
