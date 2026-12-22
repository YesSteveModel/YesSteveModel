# 渲染观测

## 本地采集

按[开发环境运行](../build.md#开发环境运行)选用同版 Java 和启用 `YSM_ENABLE_TRACY` 的原生开发库。Tracy 0.15.0 查看器或 `tracy-capture -a 127.0.0.1 -o sample.tracy` 连接本机，连接本身不会开启 GPU 采样。发布库没有 GPU 事件入口。本地玩家进入世界后使用以下客户端命令。

| 命令 | 行为 |
|---|---|
| `/ysmclient gpu start` | 连续记录。观察冷准备时在申请新的 FULL 目标前开始，观察已有目标的首绘时在触发动作前开始 |
| `/ysmclient gpu detail` | 记录 120 个外帧，附加实际采样纹理名与几何绘制范围。复现前先隔离资产与场景 |
| `/ysmclient gpu stop` | 停止接收并放弃未返端点。写线程异步收尾，末行列出丢弃数和记录峰值，缺末行时记录可能不完整 |

同一时间只开一个文件。命令回显的 CSV 位于游戏工作目录的 `logs`，与查看器另存的时间线一同保留。无连接时仍可用 CPU 侧表。先停采再结束游戏，进程退出不会等待磁盘。Tracy 同版 `tracy-csvexport -u sample.tracy` 查看 CPU，`-g` 查看 GPU。导出器可能省略零时长，以 CSV 的成对时间值复算。

## 重算与定位

在仓库根目录运行 `python tools/render_trace.py <file.csv>`。用 `--first N --last M` 分离冷启动与稳态，用 `--call 0` 查世界调用外的工作。一次文件对应一次复现场景。区间按会话、连接、上下文、模式、阶段、事件、物理变体、项序、遍序、尺寸和输出分类。单位为 ns，中位数偶数取中间两值均值，P95 取第 ⌈0.95n⌉ 项。缺测单列，无有效值留空。

- `frame`、`outside`、`call`、`parentCall` 见[外帧归属](../architecture/client-frame.md#世界特效窗口)。`id` 给提交顺序，`parent` 指向包含它的区间。CPU 墙钟包括插桩与驱动停顿。GPU 时间戳只给命令流跨度，锚点只供查看器摆放轨道。两种时钟没有可信的排队时间推断，父子时长也不能相加。回收延迟取 `collected - frame`。
- `budget` 是设备计费批次，`frame` 从采集开始编号。[静态准备](../architecture/rendering/overview.md#特效设备服务)在启动任务 Startup 或外帧入口 Cold 推进。整次 render 重入沿用外帧编号和额度。进入世界后开启的采集看不到启动批次。已发布目标在会话内首次借用时也会记录 Declaration 和 Demand，不能据此认定重新编译或上传。
- Temporary 与 Composite 的 `item` 是 A 锁定的两段共用名额（1–4，其他行填 0），`reason` 是声明下标，`pass` 从本项第 0 遍算起。两次前置同为 TEMP，按 `source` 和 `pass` 关联程序。多个实例可共用一份声明和程序，逐次绘制按 `call`、`item`、`pass` 定位。用 `id` 还原实际发出顺序，锁定后中止的项可能只有前置遍。
- `stage` 的 1、2 对应 A、B。按 `kind` 区分融合与分别回写。`variant` 对应实际程序的 Variant 序号，`output` 对应 EffectTargets.Output 序号。目标格式为第一附件 GL 枚举，双输出另带 RGBA16F，加权另带 R32F，第三附件为 RGBA16F。输入位图 `inputs` 指向已绑定且链接活跃的采样槽，明细中的 input0–8 为对应 GL 名，单独的 input 表示槽 0 绑定或 blit 源。GL 名只在同代内使用。
- `CPU` 为纯 CPU 事件，`OK` 和仅有本地跨度的 `LOCAL` 可计入分位。DISCONNECTED、UNAVAILABLE、FULL、REJECTED 分别表示无连接、计时不可用、无完整查询对和桥接拒收。CLOCK 或 LOST 表示时钟异常或失去端点，本流未返样本一起作废。记录环有 16384 行，查询池有 1024 对，每外帧最多检查 256 个端点。慢消费者使新记录被丢弃，详见[宿主状态与退出](../architecture/rendering/effects-gl-state.md#开发观测)。

`ContourClear`、`ContourSource` 与 `ContourComposite` 是一次世界调用内的多人索引首清、各份正文与共享合成。合成行给出外包范围，分格时不等于实际覆盖面积。`MaskClear` 与 `Mask` 即使使用同一个整数目标，也只归[本机掩码](../architecture/rendering/effects-pipeline.md#目标寿命)。

清除和绘制的 `width,height` 为实际目标尺寸，`x,y,w,h` 为左下原点的写入范围上界。几何仍受覆盖和深度测试限制。WeightedClear 与加权绘制同范围，EmissionClear 与 BloomClear 均为整面清除，后者只在该层降采样未整写时出现。用[逐层范围](../architecture/rendering/effects-pipeline.md#颜色和覆盖)区分加权图读取与融合写入，不能把回写面积直接当作加权成本。

## 从准备到首绘

每次采集单独关联编号，0 表示未建立关联。区分目标等待、共享工作与视图绘制，避免把多个声明的等待相加。

| 事件 | `source` | `resource` | 读法 |
|---|---|---|---|
| FullRequest → Prepared | 目标 | 0 | 初次或换代请求，FullRequest 的 `reason=1` 表示必需默认。Prepared 含设备不支持和确定失败 |
| Published / Withdraw | 目标 | 0 | Published 记录首次宿主发布，换代重建无需再发布。Withdraw 表示撤下该代结果，不能据此推断 GL 删除时刻 |
| Declaration | 声明的程序位置 | 目标 | `reason` 为声明下标，内建填 -1，`pass` 为遍序 |
| Demand（程序） | 声明的程序位置 | 共享程序 | `reason` 为变体序号 |
| Demand（图像） | 目标 | 物理表示 | `reason` 为槽号取负再减一。同目标共用表示只登记一次 |
| Eligible | 目标 | 0 | 本项在会话内首次通过静态依赖检查，`reason` 为主变体序号，仍可能挂接失败 |
| Selected / FirstDraw | 同 Demand | 同 Demand | 本次使用关系首次锁定和首绘，锁定后仍可撤权 |

排查首次发布时，按同一目标和设备代核对 Prepared 与 Published。若宿主接管期间换代，旧代已经 Prepared 也可能没有 Published。已发布目标重建后只看 Prepared 会漏掉失效窗口，需同时查 Withdraw 和新代首次实际提交。

共享的物理工作看 `job`。目标先持有整份清单再轮转入队，Demand 可以早于 Queued，不能据此认定工作已获等待位。图像 Queued、Shared 可指向解码条目，同一解码可供不同表示使用。Dispatch 对应 Background 的后台时段，Released 记录实际归还，ExitLost 表示停采或交接容量不足。Retire 记录设备条目退出。Harvest 的 `reason` 0–3 依次为取得像素、未取得像素或阶段源码、Bake 命中和冷生成。Deferred 的 1–6 依次为后台预算、执行器、同步启动、在途链接、墙钟额度和上传受限，7 表示程序失败。

## 缺行与归属

末行 `dropped` 是全文件未写入的行数，含丢失入口和随之抑制的每次开行。它与已有行的 GPU 缺测分开统计。即使写线程中途跟上，也要等缺失作用域退出才恢复。批次存在但缺少 DrawRange 时，以批次的绘制数为准。批次本身缺失时，父行不代计。缺失的准备、发布、首绘或撤销事件不会补发，缺行时无法从后续绘制反推首次使用或撤销时点。

Background、Released 和 ExitLost 的 `call`、`parentCall`、`parent`、`stage` 均为 0，因而也会出现在 `--call 0` 中。帧号、预算帧、上下文和连接只描述收取现场，原派发取同一会话和工作号的 Dispatch。缺少对应行时保留缺口。共享请求在新会话中可有 Demand、Harvest 或驱动提交，但不能由此补算后台成本。只在原会话与派发连接仍匹配时记录一次 Background。连接变化时放弃尚未收取的时段并记 ExitLost，仍可单独观察归还。停采时尚未归还的任务也记 ExitLost，记录环已满时看文件末尾的 dropped。

## 抓帧对照

仅在只含内建或有权分析的本地样例的独立进程抓帧。按提交顺序、程序、附件、范围和采样槽对应实际调用。回放工具会重编号，复核程序时在 `GlProgramLink` 交给驱动处分别比对冷生成与区域命中两阶段的最终字节，再用本次声明的来源映射查行号。只替换一个采样或写入变量复跑。缺行号、厂商计数器或校准时保留可证实的调用和敏感度，单次回放耗时不替代连续样本。
