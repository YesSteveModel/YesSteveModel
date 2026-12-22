# 资源诊断

资源跟踪观察所属端实际完成的工作。按需快照提供客户端可达对象的观测入口。资源生命周期以[运行作用域](../architecture/runtime/overview.md#运行作用域与所有权)为准。

## 日志与快照

- **持续跟踪**默认关闭。`/ysmclient trace resource true|false` 设置本客户端，`/ysm trace resource true|false` 设置当前逻辑服务端。跟踪归属与结算边界见[运行时跟踪](../architecture/runtime/overview.md#跟踪归属与结算)。
- **按需快照**在持续跟踪关闭时也可用。执行 `/ysmclient resource dump geo|anim|texture|rendertarget|gui_entity|client_level` 将当前可达对象及 identity 写入日志，聊天栏回复计数。跟踪表使用弱引用，不计入未求值的惰性动画，也不触发加载、GC 或持有 lease。

## 模型纹理诊断

核查集成服两端时，对照 `/ysm model errors`、重载回执和 `/ysmclient model errors`。前两者只报告[共享扫描](../architecture/model-management/catalog/overview.md#纹理告警)。客户端将设备超限项单列为错误并省略同一来源的大图告警，其他问题仍可见。远端只显示当前已激活且允许取得运行资产的成员，按发布地址定位，尺寸取本次实际使用的表示。查询不会拉取元数据或图片。

## 工作阶段与日志粒度

共享准备和派生缓存写入沿实际执行请求归端。后续调用记录实际加入或复用，样例可定位到同一目标。会话切换时在途诊断可能跨窗口出现。GUI 设置只过滤 ENTITY 和 ANIMATION，预览产生的资源工作仍按本端 RESOURCE 设置记录。

| 资源 | 准备、缓存与复用 | 退役与释放依据 |
| --- | --- | --- |
| 几何 | 逐次报告 bake 和缓存加载结果，使用制品键或 intrinsic 资源名。缓存写入区分 staging 与提交。Ready 或共享准备复用记录在取得处。 | `GeoModel` 报告弱登记与撤销。Native 在最后一份 `shared_ptr` 销毁 backing 后报告释放，渲染状态可以比 Java wrapper 持有更久。 |
| 动画 | 按 set 报告准备、暂存、提交、磁盘索引加载和驻留复用。惰性 payload 只在实际加载并绑定后计数，缓存验证读取归本次写入。 | `AnimationStore` 封口时报告退役，最后一份活动借用归还后清理并报告关闭。动画 Java 对象的内存由 GC 回收。 |
| Molang | FULL 记录实际编译、制品缓存来源、加载和绑定。普通 GUI 的解释程序按求值轮次计入新程序的准备结果及耗时，直接内存命中贡献零次准备。 | AOT 或解释模块封口时报告退役。引擎租用引用按原寿命归还，JVM 决定其后的类卸载。 |
| 纹理 | 记录预览磁盘加载、像素解码、驻留复用与宿主上传及登记，Oculus 组件有独立释放端点。 | 映射撤销和清理排队各有记录，GL 释放根据宿主对实际纹理 ID 执行的删除确认。 |
| 音频 | 记录验证后的首块、实际 decoder 创建或恢复、PCM 解码和缓存保留或复用。暖路径复用 PCM 或 checkpoint。 | 缓存过期和淘汰撤销缓存引用，活动 decoder 在真正关闭时单独报告。播放事件归 ANIMATION。 |

关闭 `RESOURCE` 后，资源准备、缓存读取和惰性加载的 INFO 与 ERROR 都不再接收新记录。开启时，目标准备失败给出模型路径、目标、纹理与原因，正常取消不报错。缓存损坏后即使重建成功，仍可看到原始失败。高频失败只保留窗口计数和有限样例。

实体安装拒绝和实际降级独立于跟踪设置，日志使用 ERROR，聊天栏只提示影响。raw 解析报告的查询方式见[目录重载](../architecture/model-management/catalog/overview.md#手动重载与预览缓存)。

## 证据边界

弱引用快照、缓存计价、lease 计数与实际堆/显存占用分属不同维度：Dump 既不能单独证明存在泄漏，也不能证明 Cleaner、宿主队列或原生 allocator 已完成物理回收。按[JVM 进程退出](../architecture/runtime/overview.md#jvm-进程退出)策略，退出时直接放弃运行资源，驻留与退休证据需在进程持续运行期间采集。
