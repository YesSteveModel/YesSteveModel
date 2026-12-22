# 客户端帧流程与宿主接入

涉及客户端实时路径的设计、实现、审查与返工，请完整阅读[客户端帧执行模型](../client-frame.md)和[实时路径开发指南](../../development/client-frame.md)。下列入口用于按调用场景追查具体契约。

## 帧内顺序

- [帧内顺序图](../client-frame.md#帧内顺序)中，世界渲染的派发与汇合包围哪些宿主调用？
- 一个实体已可绘制时，哪些[共享登记](../integration/overview.md#共享事实读写窗口)还不能修改？
- [设备准备](../rendering/overview.md#特效设备服务)可跨外帧，先于目标首次发布。无世界调用时谁推进程序和图像？重入整个 `GameRenderer.render` 时如何沿用外帧额度并在异常退出后恢复？同帧多个视图如何分别选择路径，又不重复提交静态资源？换代时如何区分仍能绘制的正文与暂时不可用的特效？
- 同帧有多次世界绘制时，哪些调用有权取得[世界特效窗口](../client-frame.md#世界特效窗口)？跨手部[主目标换代](../rendering/effects-gl-state.md#设备与附件)或跳过 B 时谁归还保活？
- 模型列表的首卡由主线程执行，何时才可[发布整批结果](../client-frame.md#执行权如何归还)？

- [观测记录](../../development/render-trace.md)中，设备冷启动、同帧多视图与后续菜单帧收取的 GPU 结果如何归属到原提交？[入口丢失](../rendering/effects-gl-state.md#开发观测)时，何时恢复父调用的记录？

## Minecraft 主线程任务

- [主线程提交的任务](../client-frame.md#minecraft-主线程任务)会立即执行还是排队？[启动等待](../runtime/overview.md#启动与进入世界)为何也能执行队列中的任务？

## Shadow 与重复绘制

- [阴影、正文与手部](../client-frame.md#shadow-与重复绘制)谁先进入？哪些入口会[另求姿态](../client-frame.md#世界物理与展示)？
- 同一姿态重复绘制时，哪些[帧状态](../rendering/overview.md#帧状态发布与借用)可复用，哪些[绘制借用](../integration/overview.md#宿主输入与绘制借用)需要重新取得？
- 共享阴影先取或没有正文绘制时，[世界物理观察](../rendering/overview.md#穿戴物理调试叠加)何时交回？哪些[安装与来源故障](../animation/entity-lifecycle.md#世界玩家视觉物理)能结束观察？
