# 模型兼容与容器语义冻结

历史格式兼容范围、等级与媒体失败边界由[模型兼容决策](../../product-decisions/requirements/req-preserve-model-semantics.md)定义。

## 兼容目标

Raw 目录、压缩包与 `v1`/`v2`/`v3` 在入口单向转为当前 Asset Container，不引入旧加密、缓存、会话或 native 模型管理（见[资产管线](overview.md#来源转换与内容准入)）。

- **Molang 指令单元**：raw/`v1`/`v2` 按 `merge_multiline_expr` 保留或换行合并三处指令字段（`timeline`/`on_entry`/`on_exit`），`v3` 保留实存向量。`origin_ver` 主版本 `< 3` 逐项严格解析，首错降为常量 `0`；其余来源整段分段按同级恢复，坏语句降 `UNSET`，`return` 结束程序（见[源码语法恢复](../animation/molang-static-language.md#来源源码与语法恢复)）。
- **默认轮盘**：raw/历史来源默认轮盘为空时补 `extra0..extra7`（名称留空），非空原样保留；运行时不对已有容器补齐。

## 容器语义冻结

运行、缓存重建与格式迁移以导出容器语义为输入（见[导出快照契约](../../product-decisions/requirements/req-preserve-model-semantics.md#bcexported-container-is-runtime-snapshot)），容器版本按 [Model Schema](../../standards/model-schema/README.md) 演进。旧单值指令按单项读入，常量 `0` 仍可执行；接收模型除法选项始终由自身 `origin_ver` 决定（见[除法语义](../animation/molang-static-language.md#来源版本与除法)）。语义相同模型各自保持独立[身份与来源](../model-management/overview.md#身份与来源)；已知差异见[格式问题](../../status/known-issues/format-and-schema.md)。
